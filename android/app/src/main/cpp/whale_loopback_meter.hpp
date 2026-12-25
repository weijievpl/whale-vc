/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
#pragma once

#include <algorithm>
#include <cmath>
#include <cstdlib>

/**
 * T-142：用声音量延迟。喇叭放半秒提示音，麦克风录回来，在录音里找它从哪个采样开始。
 *
 * 提示音是三声对数扫频（1.2 → 9 kHz，各 100 ms），间隔一长一短：不等距，回声和节拍凑不出同样的三声。
 * 找的时候和标准的一声逐点比「像不像」（归一化互相关的包络，1 = 一模一样，与音量无关），三声取最不像的
 * 那一声算数。只有够像、比别处都像得多、三声的间距也对，才算听到；否则宁可说没量准。
 *
 * noexcept、零堆分配、不留状态；工作区由调用方给。一次要几十毫秒，不在实时线程上用。
 */
namespace whale_loopback {

inline constexpr int kRate = 48'000;
inline constexpr int kNote = 4'800;
inline constexpr int kNotes = 3;
inline constexpr int kStarts[kNotes] = {0, 8'160, 19'200};
inline constexpr int kToneSamples = 24'000;

inline constexpr int kFftBits = 17;
inline constexpr int kFft = 1 << kFftBits;
/** 工作区多少个 float：录音与标准音各一份复数，再加一份原样的录音。 */
inline constexpr int kScratch = 5 * kFft;
/** 录音最长 2.6 秒，最短也要放得下整段提示音。 */
inline constexpr int kMaxRecording = kFft - kNote;

struct Heard {
    /** 提示音从录音的第几个采样开始，带小数。 */
    float at = 0.0F;
    /** 三声里最不像的那一声有多像，0..1。 */
    float likeness = 0.0F;
    /** 比别处最像的地方高几倍，封顶 999。 */
    float lead = 0.0F;
    /** 三声各自量出来的位置差多少个采样。 */
    int spread = 0;
};

namespace detail {

inline constexpr double kPi = 3.14159265358979323846;
inline constexpr double kLow = 1'200.0;
inline constexpr double kHigh = 9'000.0;
/** 每一声头尾各 10 ms 淡入淡出，不咔哒。 */
inline constexpr int kFade = 480;

/** 一声里第 i 个采样的相位与音量。 */
inline void note(int i, double& phase, double& gain) noexcept {
    const double octaves = std::log(kHigh / kLow);
    const double t = static_cast<double>(i) / kNote;
    phase = 2.0 * kPi * kLow * (static_cast<double>(kNote) / kRate) / octaves * (std::exp(octaves * t) - 1.0);
    const double edge = std::min(1.0, (std::min(i, kNote - 1 - i) + 0.5) / kFade);
    gain = 0.5 - 0.5 * std::cos(kPi * edge);
}

/** 正变换：自然顺序进、乱序出；下面的逆变换乱序进、自然顺序出。两边都省掉重排，逐点相乘不受影响。 */
inline void forward(float* z) noexcept {
    for (int size = kFft; size >= 2; size >>= 1) {
        const int half = size / 2;
        const double turn = -2.0 * kPi / size;
        const double stepRe = std::cos(turn), stepIm = std::sin(turn);
        double re = 1.0, im = 0.0;
        for (int j = 0; j < half; ++j) {
            const auto wr = static_cast<float>(re), wi = static_cast<float>(im);
            for (int at = j; at < kFft; at += size) {
                float* a = z + 2 * at;
                float* b = a + 2 * half;
                const float dr = a[0] - b[0], di = a[1] - b[1];
                a[0] += b[0];
                a[1] += b[1];
                b[0] = dr * wr - di * wi;
                b[1] = dr * wi + di * wr;
            }
            const double next = re * stepRe - im * stepIm;
            im = re * stepIm + im * stepRe;
            re = next;
        }
    }
}

inline void inverse(float* z) noexcept {
    for (int size = 2; size <= kFft; size <<= 1) {
        const int half = size / 2;
        const double turn = 2.0 * kPi / size;
        const double stepRe = std::cos(turn), stepIm = std::sin(turn);
        double re = 1.0, im = 0.0;
        for (int j = 0; j < half; ++j) {
            const auto wr = static_cast<float>(re), wi = static_cast<float>(im);
            for (int at = j; at < kFft; at += size) {
                float* a = z + 2 * at;
                float* b = a + 2 * half;
                const float br = b[0] * wr - b[1] * wi, bi = b[0] * wi + b[1] * wr;
                b[0] = a[0] - br;
                b[1] = a[1] - bi;
                a[0] += br;
                a[1] += bi;
            }
            const double next = re * stepRe - im * stepIm;
            im = re * stepIm + im * stepRe;
            re = next;
        }
    }
    for (int i = 0; i < 2 * kFft; ++i) z[i] /= static_cast<float>(kFft);
}

}  // namespace detail

/** 写出提示音，共 [kToneSamples] 个采样；三声之间是静音。 */
inline bool tone(float* out, int samples, float level) noexcept {
    if (out == nullptr || samples != kToneSamples || !(level > 0.0F && level <= 1.0F)) return false;
    std::fill(out, out + samples, 0.0F);
    for (const int start : kStarts) {
        for (int i = 0; i < kNote; ++i) {
            double phase = 0.0, gain = 0.0;
            detail::note(i, phase, gain);
            out[start + i] = level * static_cast<float>(gain * std::sin(phase));
        }
    }
    return true;
}

/** 把录音搬进工作区。太短、太长、有坏样本就拒绝。 */
inline bool load(const float* recording, int samples, float* scratch) noexcept {
    if (recording == nullptr || scratch == nullptr) return false;
    if (samples < kToneSamples + kNote || samples > kMaxRecording) return false;
    float* raw = scratch + 4 * kFft;
    for (int i = 0; i < samples; ++i) {
        if (!std::isfinite(recording[i])) return false;
        raw[i] = recording[i];
    }
    return true;
}

/** 在 [load] 搬好的 [samples] 个采样里找提示音；工作区会被改写。false = 参数不对。 */
inline bool search(float* scratch, int samples, Heard& heard) noexcept {
    if (scratch == nullptr || samples < kToneSamples + kNote || samples > kMaxRecording) return false;
    float* sound = scratch;
    float* other = scratch + 2 * kFft;
    const float* raw = scratch + 4 * kFft;
    std::fill(scratch, scratch + 4 * kFft, 0.0F);
    for (int i = 0; i < samples; ++i) sound[2 * i] = raw[i];
    // 标准音是复数的，乘出来的模就是包络，与喇叭把相位转了多少无关。
    double own = 0.0;
    for (int i = 0; i < kNote; ++i) {
        double phase = 0.0, gain = 0.0;
        detail::note(i, phase, gain);
        other[2 * i] = static_cast<float>(gain * std::cos(phase));
        other[2 * i + 1] = static_cast<float>(gain * std::sin(phase));
        own += 0.5 * gain * gain;
    }
    detail::forward(sound);
    detail::forward(other);
    for (int i = 0; i < kFft; ++i) {
        const float ar = sound[2 * i], ai = sound[2 * i + 1], br = other[2 * i], bi = other[2 * i + 1];
        sound[2 * i] = ar * br + ai * bi;
        sound[2 * i + 1] = ai * br - ar * bi;
    }
    detail::inverse(sound);

    // like[p]：从 p 起的一声那么长，和标准音有多像。
    const int places = samples - kNote + 1;
    float* like = other;
    double loudest = 0.0, power = 0.0;
    for (int i = 0; i < samples; ++i) {
        power += static_cast<double>(raw[i]) * raw[i];
        if (i >= kNote) power -= static_cast<double>(raw[i - kNote]) * raw[i - kNote];
        loudest = std::max(loudest, power);
    }
    // 静得只剩变换误差的地方不能被归一化放大：至少按 -100 dBFS、且按最响处的千万分之一算。
    const double least = std::max(1e-10 * kNote, 1e-7 * loudest);
    power = 0.0;
    for (int i = 0; i < kNote - 1; ++i) power += static_cast<double>(raw[i]) * raw[i];
    for (int p = 0; p < places; ++p) {
        const double in = raw[p + kNote - 1];
        power += in * in;
        const double re = sound[2 * p], im = sound[2 * p + 1];
        like[p] = static_cast<float>(std::sqrt((re * re + im * im) / (own * std::max(power, least))));
        power -= static_cast<double>(raw[p]) * raw[p];
    }

    // 三声取最不像的那一声。
    const int starts = samples - kToneSamples + 1;
    const auto all = [like](int p) noexcept {
        float worst = like[p + kStarts[0]];
        for (int n = 1; n < kNotes; ++n) worst = std::min(worst, like[p + kStarts[n]]);
        return worst;
    };
    int best = 0;
    for (int p = 1; p < starts; ++p) {
        if (all(p) > all(best)) best = p;
    }
    // 直达声可能不如桌面反射响：往前 10 ms 里，先到六成的那个峰就是它。
    const float bar = 0.6F * all(best);
    for (int p = std::max(1, best - kRate / 100); p < best; ++p) {
        if (all(p) >= bar && all(p) >= all(p - 1) && all(p) > all(p + 1)) {
            best = p;
            break;
        }
    }

    // 每一声自己最像的位置，前后各看 2 ms。
    int first = kRate, last = -kRate;
    for (const int start : kStarts) {
        const int from = std::max(0, best + start - kRate / 500);
        const int to = std::min(places - 1, best + start + kRate / 500);
        int peak = from;
        for (int p = from; p <= to; ++p) {
            if (like[p] > like[peak]) peak = p;
        }
        first = std::min(first, peak - start);
        last = std::max(last, peak - start);
    }

    // 别处最像的有多像：自己、以及错开一声对上的地方不算（前后各 30 ms）。
    float rival = 0.0F;
    for (int p = 0; p < starts; ++p) {
        bool ours = false;
        for (int a = 0; a < kNotes; ++a) {
            for (int b = 0; b < kNotes; ++b) ours = ours || std::abs(p - best - kStarts[a] + kStarts[b]) < 1'440;
        }
        if (!ours) rival = std::max(rival, all(p));
    }

    float fraction = 0.0F;
    if (best > 0 && best < starts - 1) {
        const float before = all(best - 1), here = all(best), after = all(best + 1);
        const float bend = before - 2.0F * here + after;
        if (bend < 0.0F) fraction = std::clamp(0.5F * (before - after) / bend, -0.5F, 0.5F);
    }
    heard.at = static_cast<float>(best) + fraction;
    heard.likeness = std::min(1.0F, all(best));
    heard.lead = heard.likeness > 0.0F ? std::min(999.0F, all(best) / std::max(rival, 1e-6F)) : 0.0F;
    heard.spread = last - first;
    return true;
}

}  // namespace whale_loopback
