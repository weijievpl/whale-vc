/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
#pragma once

#include <algorithm>
#include <cmath>
#include <cstddef>
#include <cstring>

/**
 * T-134 ①：浊音 / 清辅音 / 真呼吸三路分频混合（UVB，实验，默认关）。
 *
 * 模型每 20 ms 才看一眼声音，爆破音和擦音的起音会被抹开，合成的噪声还常带一圈圈的金属感。
 * 这里每 5 ms 判断一次麦克风里（已经降过噪）的声音是哪一种：
 *  - 浊音：一个样本都不动，全部用模型的；
 *  - 清辅音：4–16 kHz 换成真声，提前 15 ms 开门，保住起音；
 *  - 呼吸：同样只换高频，门开得慢一些，免得忽有忽无。
 * 4 kHz 以下、16 kHz 以上始终是模型的声音。
 *
 * - 真声取自与本块输出同一个窗口的同一段时间，天然对齐，不另加延迟；分频是线性相位 FIR，前视由调用方给出。
 * - 过渡按功率互补（两路噪声互不相关）；门全开时模型的高频被整个拿掉，不会两路相加出梳状滤波。
 * - 真声的音量跟着模型的齿音走，但不偏离「两边整体响度之比」超过 6 dB。
 * - noexcept、零堆分配：跨块状态与工作区都在调用方给的 memory 里，全零就是初始状态。
 */
namespace whale_uvb {

/** 48 kHz 下 5 ms。 */
inline constexpr int kHop = 240;
/** 分频 FIR 的半长（1 ms）；模型输出在块后至少还要给这么多。 */
inline constexpr int kHalf = 48;
/** 麦克风声在本块前后各多给 50 ms。 */
inline constexpr int kMargin = 2400;
/** 单块最多 640 ms；出货最长一块是 500 ms。 */
inline constexpr int kMaxHops = 128;

struct Block {
    float* samples;       // 本块的模型输出，原地改写
    const float* next;    // 模型输出紧接着本块的 kHalf 个样本
    const float* voice;   // 麦克风声：与本块同一段时间，前后各多 kMargin 个样本
    int hops;             // 本块长 = hops · kHop
    bool fresh;           // 刚开始或上一块是静音：不承接上一块末尾
    bool open;            // false = 开关关了，把还开着的门收回来
};

struct Report {
    bool accepted;    // false = 输入里有 NaN、无穷大或大得离谱的数，本块没有动过
    int consonants;   // 换成真声的清辅音跳数
    int breaths;      // 换成真声的呼吸跳数
    bool limited;     // 为了不削波收窄过
};

namespace detail {

typedef float F32x4 __attribute__((vector_size(16)));

inline constexpr double kSampleRate = 48000.0;
/** 有没有周期在 4 kHz 上判断：窗长 32 ms，滞后 2–16.75 ms（60–500 Hz；更高的音在整数倍周期上同样有峰）。 */
inline constexpr int kDecimate = 12;
inline constexpr int kLowHalf = 96;
inline constexpr int kLowHop = kHop / kDecimate;
inline constexpr int kWindow = 128;
inline constexpr int kMinLag = 8;
inline constexpr int kMaxLag = 67;
/** 开门提前几跳，呼吸前后各平均几跳；判断一块因此要多看前 3 跳、后 5 跳。 */
inline constexpr int kLead = 3;
inline constexpr int kSlow = 2;
inline constexpr int kBefore = 3;
inline constexpr int kAfter = kLead + kSlow;
inline constexpr int kMaxTotal = kMaxHops + kBefore + kAfter;

inline constexpr float kAperiodic = 0.45F;
inline constexpr float kPeriodic = 0.70F;
/** 低频比说话时低这么多就不算浊音（辅音里残留的嗡声、上一个字的尾巴）。 */
inline constexpr float kVoicedFromDb = -34.0F;
inline constexpr float kVoicedFullDb = -24.0F;
inline constexpr float kSpeechFloorDb = -60.0F;
/** 高频底噪的上下限：比 −45 dB 还响的不会是底噪；真静音按 −83 dB 算。 */
inline constexpr float kHighestFloorDb = -45.0F;
inline constexpr float kLowestFloorDb = -83.0F;
/** 高频比说话电平低这么多的清音算呼吸，不算辅音（只影响计数）。 */
inline constexpr float kBreathDb = -24.0F;
/** 输出峰值上限：换进来的高频只用剩下的余量。 */
inline constexpr float kCeiling = 0.98F;
/** 一块的能量到了这个数就不是声音，和 NaN、无穷大一样不处理。 */
inline constexpr float kAbsurdPower = 1e12F;

/** 跨块状态。全是 float 且全零有意义，所以调用方给一段清零的数组就行。 */
struct State {
    float gate;             // 上一块末尾门开了多少
    float history[kHalf];   // 上一块末尾的模型输出
    float speechAboveDb;    // 说话时的低频电平，比 kSpeechFloorDb 高多少
    float floorDb;          // 高频底噪；0 = 还不知道
    float gain;             // 上一块末尾的真声增益；0 = 还没有
    float wetLoud;          // 浊音处的能量，两边之比就是整体响度比
    float dryLoud;
    float wetHigh;          // 开门处的高频能量
    float dryHigh;
};
inline constexpr int kStateFloats = static_cast<int>(sizeof(State) / sizeof(float));

inline F32x4 load4(const float* p) noexcept {
    F32x4 v;
    std::memcpy(&v, p, sizeof v);
    return v;
}

inline float dot(const float* a, const float* b, int n) noexcept {
    F32x4 s0{};
    F32x4 s1{};
    int i = 0;
    for (; i + 8 <= n; i += 8) {
        s0 += load4(a + i) * load4(b + i);
        s1 += load4(a + i + 4) * load4(b + i + 4);
    }
    s0 += s1;
    float sum = s0[0] + s0[1] + s0[2] + s0[3];
    for (; i < n; ++i) sum += a[i] * b[i];
    return sum;
}

inline float decibel(float power) noexcept { return 10.0F * std::log10(power + 1e-12F); }

/** 从 low 到 high 平滑地由 0 升到 1。 */
inline float ramp(float x, float low, float high) noexcept {
    const float t = std::clamp((x - low) / (high - low), 0.0F, 1.0F);
    return t * t * (3.0F - 2.0F * t);
}

inline double besselI0(double x) noexcept {
    double sum = 1.0;
    double term = 1.0;
    for (int k = 1; k < 40; ++k) {
        const double r = x / (2.0 * static_cast<double>(k));
        term *= r * r;
        sum += term;
    }
    return sum;
}

/** Kaiser 窗低通的半边系数 h[0..half]，直流增益为 1。 */
inline void lowPass(double cutoffHz, int half, double* h) noexcept {
    constexpr double kBeta = 5.0;
    const double pi = std::acos(-1.0);
    const double cutoff = cutoffHz / kSampleRate;
    double sum = 0.0;
    for (int j = 0; j <= half; ++j) {
        const double x = static_cast<double>(j);
        const double t = x / static_cast<double>(half);
        const double ideal = j == 0 ? 2.0 * cutoff : std::sin(2.0 * pi * cutoff * x) / (pi * x);
        h[j] = ideal * besselI0(kBeta * std::sqrt(1.0 - t * t)) / besselI0(kBeta);
        sum += j == 0 ? h[j] : 2.0 * h[j];
    }
    for (int j = 0; j <= half; ++j) h[j] /= sum;
}

struct Filters {
    float band[kHalf + 1];        // 4–16 kHz 带通，对称，只存半边
    float low[2 * kLowHalf + 1];  // 1.2 kHz 低通

    Filters() noexcept {
        double upper[kHalf + 1];
        double lower[kHalf + 1];
        lowPass(16000.0, kHalf, upper);
        lowPass(4000.0, kHalf, lower);
        for (int j = 0; j <= kHalf; ++j) band[j] = static_cast<float>(upper[j] - lower[j]);
        double speech[kLowHalf + 1];
        lowPass(1200.0, kLowHalf, speech);
        for (int j = 0; j <= kLowHalf; ++j) {
            low[kLowHalf + j] = static_cast<float>(speech[j]);
            low[kLowHalf - j] = static_cast<float>(speech[j]);
        }
    }
};

inline const Filters& filters() noexcept {
    static const Filters f;
    return f;
}

/** 线性相位带通：out[i] 对应 x[i]，x 两侧各须有 kHalf 个样本可读。 */
inline void bandPass(const float* x, const float (&h)[kHalf + 1], int count, float* out) noexcept {
    int i = 0;
    for (; i + 8 <= count; i += 8) {
        F32x4 a = load4(x + i) * h[0];
        F32x4 b = load4(x + i + 4) * h[0];
        for (int j = 1; j <= kHalf; ++j) {
            a += (load4(x + i - j) + load4(x + i + j)) * h[j];
            b += (load4(x + i + 4 - j) + load4(x + i + 4 + j)) * h[j];
        }
        std::memcpy(out + i, &a, sizeof a);
        std::memcpy(out + i + 4, &b, sizeof b);
    }
    for (; i < count; ++i) {
        float sum = x[i] * h[0];
        for (int j = 1; j <= kHalf; ++j) sum += (x[i - j] + x[i + j]) * h[j];
        out[i] = sum;
    }
}

/** 归一化自相关在各个滞后里的最大值；够到 kPeriodic 就不再往下找。 */
inline float periodicity(const float* x) noexcept {
    double head = 0.0;  // 前 kWindow − lag 个样本的能量
    for (int i = 0; i < kWindow; ++i) head += static_cast<double>(x[i]) * static_cast<double>(x[i]);
    double tail = head;  // 后 kWindow − lag 个样本的能量
    double best = 0.0;
    for (int lag = 1; lag <= kMaxLag && best < static_cast<double>(kPeriodic); ++lag) {
        const double last = static_cast<double>(x[kWindow - lag]);
        const double first = static_cast<double>(x[lag - 1]);
        head -= last * last;
        tail -= first * first;
        if (lag < kMinLag) continue;
        const double product = static_cast<double>(dot(x, x + lag, kWindow - lag));
        if (product <= 0.0) continue;
        best = std::max(best, product / (std::sqrt(std::max(head, 0.0) * std::max(tail, 0.0)) + 1e-10));
    }
    return static_cast<float>(best);
}

constexpr int lowCount(int hops) noexcept { return (kBefore + hops + kAfter - 1) * kLowHop + kWindow; }

/** 第 hop 跳的模型输出，两侧各带 kHalf 个样本：块首接上一块末尾，块尾接调用方给的前视。 */
inline void gather(const Block& in, const float (&history)[kHalf], int hop, float* window) noexcept {
    constexpr int kSize = kHop + 2 * kHalf;
    const int from = hop * kHop - kHalf;
    const int before = std::max(-from, 0);
    const int start = std::max(from, 0);
    const int own = std::min(in.hops * kHop - start, kSize - before);
    const int after = kSize - before - own;
    const auto copy = [](float* to, const float* source, int n) noexcept {
        if (n > 0) std::memcpy(to, source, static_cast<std::size_t>(n) * sizeof(float));
    };
    copy(window, history + kHalf - before, before);
    copy(window + before, in.samples + start, own);
    copy(window + before + own, in.next, after);
}

/**
 * 半跳里门从 from 线性走到 to：change 进来是模型的高频，出去是「真声高频 − 模型高频」按门加权后的改动量。
 * 真声权重 m·√(3−2m)、模型权重 (1−m)·√(1+2m)，平方和恒为 1。
 */
inline void crossfade(const float* voiceHigh, float* change, float from, float to, float gain, float gainStep) noexcept {
    constexpr int kSamples = kHop / 2;
    const float slope = (to - from) / static_cast<float>(kSamples);
    for (int i = 0; i < kSamples; ++i) {
        const float x = static_cast<float>(i);
        const float m = from + slope * x;
        const float voice = m * std::sqrt(3.0F - 2.0F * m) * (gain + gainStep * x);
        const float model = (1.0F - m) * std::sqrt(1.0F + 2.0F * m);
        change[i] = voice * voiceHigh[i] - (1.0F - model) * change[i];
    }
}

inline float peak(const float* x, int n) noexcept {
    float top = 0.0F;
    for (int i = 0; i < n; ++i) top = std::max(top, std::fabs(x[i]));
    return top;
}

inline void save(const State& s, float* memory) noexcept { std::memcpy(memory, &s, sizeof s); }

}  // namespace detail

/** blend 需要的 memory 长度（float 个数）；全零就是初始状态。 */
constexpr int memoryFloats(int hops) noexcept {
    return detail::kStateFloats + detail::lowCount(hops) + (detail::kBefore + hops + detail::kAfter) * kHop + hops * kHop;
}

/** 处理一块。调用方保证 1 ≤ hops ≤ kMaxHops、各指针按 Block 的说明够长且互不重叠、memory 长 ≥ memoryFloats(hops)。 */
inline Report blend(const Block& in, float* memory) noexcept {
    using namespace detail;
    State s;
    std::memcpy(&s, memory, sizeof s);
    const int count = in.hops * kHop;
    const float modelPower = dot(in.samples, in.samples, count);
    if (!(modelPower + dot(in.next, in.next, kHalf) + dot(in.voice, in.voice, count + 2 * kMargin) < kAbsurdPower)) {
        save(State{}, memory);  // 坏样本不能留在状态里，否则后面每一块都会坏
        return {false, 0, 0, false};
    }
    if (in.fresh) {
        s.gate = 0.0F;
        std::fill_n(s.history, kHalf, 0.0F);
    }
    Report report{true, 0, 0, false};
    const float gateBefore = s.gate;
    const auto leave = [&](bool untouched) noexcept {
        // 记住的是模型自己的末尾：改动只加在播出去的声音上。
        if (untouched) std::memcpy(s.history, in.samples + count - kHalf, sizeof s.history);
        save(s, memory);
        return report;
    };
    if (!in.open && gateBefore <= 0.0F) return leave(true);

    const Filters& f = filters();
    const int total = kBefore + in.hops + kAfter;
    float* const low = memory + kStateFloats;
    float* const voiceHigh = low + lowCount(in.hops);
    float* const change = voiceHigh + total * kHop;
    // 下标 k 是「块首往前 kBefore 跳」起数的第几跳。
    const float* const origin = in.voice + kMargin - kBefore * kHop;
    bandPass(origin, f.band, total * kHop, voiceHigh);
    const float* const lowOrigin = origin + kHop / 2 - (kWindow / 2) * kDecimate - kLowHalf;
    for (int i = 0; i < lowCount(in.hops); ++i) low[i] = dot(f.low, lowOrigin + i * kDecimate, 2 * kLowHalf + 1);

    const auto isOwn = [&](int k) noexcept { return k >= kBefore && k < kBefore + in.hops; };
    float highDb[kMaxTotal];
    for (int k = 0; k < total; ++k) {
        highDb[k] = decibel(dot(voiceHigh + k * kHop, voiceHigh + k * kHop, kHop) / static_cast<float>(kHop));
    }
    // 底噪看相邻三跳里最响的一跳：声音刚起、刚停的那一跳只有半截，会显得比底噪还安静。
    const auto around = [&](int k) noexcept { return std::max({highDb[k - 1], highDb[k], highDb[k + 1]}); };
    if (s.floorDb >= 0.0F) {
        // 第一块还不知道底噪：从这一块里最安静的地方开始。
        s.floorDb = kHighestFloorDb;
        for (int k = kBefore; k < kBefore + in.hops; ++k) s.floorDb = std::min(s.floorDb, around(k));
        s.floorDb = std::max(s.floorDb, kLowestFloorDb);
    }

    float voiced[kMaxTotal];
    float strong[kMaxTotal];
    float weak[kMaxTotal];
    float speechDb = kSpeechFloorDb + s.speechAboveDb;
    for (int k = 0; k < total; ++k) {
        const float* const x = low + k * kLowHop;
        const float power = dot(x, x, kWindow) / static_cast<float>(kWindow);
        const float levelDb = decibel(power);
        const float periodic = power > 1e-9F && levelDb > speechDb + kVoicedFromDb ? periodicity(x) : 0.0F;
        if (isOwn(k)) {
            // 说话电平升得快、每秒只降 10 dB；底噪每秒最多降 100 dB、只升 6 dB。
            speechDb = periodic >= kPeriodic && levelDb > speechDb ? speechDb + 0.5F * (levelDb - speechDb)
                                                                    : std::max(kSpeechFloorDb, speechDb - 0.05F);
            s.floorDb = std::clamp(s.floorDb + std::clamp(around(k) - s.floorDb, -0.5F, 0.03F), kLowestFloorDb, kHighestFloorDb);
        }
        voiced[k] = ramp(periodic, kAperiodic, kPeriodic) * ramp(levelDb - speechDb, kVoicedFromDb, kVoicedFullDb);
        const float aboveFloor = highDb[k] - s.floorDb;
        strong[k] = ramp(aboveFloor, 10.0F, 18.0F);
        weak[k] = ramp(aboveFloor, 3.0F, 8.0F);
    }
    s.speechAboveDb = speechDb - kSpeechFloorDb;

    float active[kMaxTotal] = {};
    for (int k = kSlow; k < total - kSlow; ++k) {
        float steady = 0.0F;
        for (int j = -kSlow; j <= kSlow; ++j) steady += weak[k + j];
        steady /= static_cast<float>(2 * kSlow + 1);
        active[k] = (1.0F - voiced[k]) * std::max(strong[k], steady);
    }

    float gate[kMaxHops] = {};
    bool any = gateBefore > 0.0F;
    if (in.open) {
        for (int h = 0; h < in.hops; ++h) {
            const int k = h + kBefore;
            float clear = 1.0F - voiced[k];
            float g = active[k];
            float loudestDb = highDb[k];
            for (int j = 1; j <= kLead; ++j) {
                clear = std::min(clear, 1.0F - voiced[k + j]);
                g = std::max(g, std::min(active[k + j], clear));
                loudestDb = std::max(loudestDb, highDb[k + j]);
            }
            gate[h] = std::min(g, 1.0F - std::max(voiced[k - 1], voiced[k + 1]));
            any = any || gate[h] > 0.0F;
            if (gate[h] >= 0.5F) ++(loudestDb >= speechDb + kBreathDb ? report.consonants : report.breaths);
        }
    }

    // 模型输出多响和麦克风多响没有固定关系：用浊音处的能量比当基准，还没有浊音时先看整块。
    const float* const voice = in.voice + kMargin;
    float wetLoud = 0.0F;
    float dryLoud = 0.0F;
    for (int h = 0; h < in.hops; ++h) {
        const float weight = voiced[h + kBefore];
        if (weight <= 0.0F) continue;
        wetLoud += weight * dot(in.samples + h * kHop, in.samples + h * kHop, kHop);
        dryLoud += weight * dot(voice + h * kHop, voice + h * kHop, kHop);
    }
    s.wetLoud = 0.8F * s.wetLoud + wetLoud;
    s.dryLoud = 0.8F * s.dryLoud + dryLoud;
    if (!any) return leave(true);
    const float loudness = std::clamp(
        s.dryLoud > 1e-6F ? std::sqrt((s.wetLoud + 1e-9F) / s.dryLoud)
                          : std::sqrt((modelPower + 1e-9F) / (dot(voice, voice, count) + 1e-9F)),
        1.0F / 16.0F, 16.0F);

    // 门在相邻两跳的中点之间线性变化：left / gate / right 是这一跳开头、正中、末尾的开度。
    const auto left = [&](int h) noexcept { return h == 0 ? gateBefore : 0.5F * (gate[h - 1] + gate[h]); };
    const auto right = [&](int h) noexcept { return h + 1 < in.hops ? 0.5F * (gate[h] + gate[h + 1]) : gate[h]; };
    const auto touched = [&](int h) noexcept { return left(h) > 0.0F || gate[h] > 0.0F || right(h) > 0.0F; };
    float wetHigh = 0.0F;
    float dryHigh = 0.0F;
    for (int h = 0; h < in.hops; ++h) {
        if (!touched(h)) continue;
        float window[kHop + 2 * kHalf];
        gather(in, s.history, h, window);
        float* const model = change + h * kHop;
        bandPass(window + kHalf, f.band, kHop, model);
        const float* const real = voiceHigh + (h + kBefore) * kHop;
        const float opened = 0.5F * (left(h) + right(h));
        wetHigh += opened * opened * dot(model, model, kHop);
        dryHigh += opened * opened * dot(real, real, kHop);
    }
    s.wetHigh = 0.6F * s.wetHigh + wetHigh;
    s.dryHigh = 0.6F * s.dryHigh + dryHigh;
    const float target = std::clamp(std::sqrt((s.wetHigh + 1e-12F) / (s.dryHigh + 1e-12F)), 0.5F * loudness, 2.0F * loudness);
    const float start = s.gain > 0.0F ? s.gain : target;
    const float gainStep = (target - start) / static_cast<float>(count);
    s.gain = target;
    s.gate = gate[in.hops - 1];

    float room[kMaxHops];  // 换进来的高频最多能留多少
    for (int h = 0; h < in.hops; ++h) {
        room[h] = 1.0F;
        if (!touched(h)) continue;
        float* const x = change + h * kHop;
        const float* const real = voiceHigh + (h + kBefore) * kHop;
        const float gain = start + gainStep * static_cast<float>(h * kHop + 1);
        crossfade(real, x, left(h), gate[h], gain, gainStep);
        crossfade(real + kHop / 2, x + kHop / 2, gate[h], right(h), gain + gainStep * static_cast<float>(kHop / 2), gainStep);
        const float* const y = in.samples + h * kHop;
        float mixed = 0.0F;
        for (int i = 0; i < kHop; ++i) mixed = std::max(mixed, std::fabs(y[i] + x[i]));
        if (mixed > kCeiling) {
            room[h] = std::max(0.0F, kCeiling - peak(y, kHop)) / std::max(peak(x, kHop), 1e-12F);
            report.limited = true;
        }
    }
    std::memcpy(s.history, in.samples + count - kHalf, sizeof s.history);

    for (int h = 0; h < in.hops; ++h) {
        if (!touched(h)) continue;
        float* const y = in.samples + h * kHop;
        const float* const x = change + h * kHop;
        if (!report.limited) {
            for (int i = 0; i < kHop; ++i) y[i] += x[i];
            continue;
        }
        // 相邻三跳取最小再线性过渡：任何一处都不超过它自己那一跳的余量，块内也没有台阶。
        const auto lowest = [&](int at) noexcept {
            const int hop = std::clamp(at, 0, in.hops - 1);
            return std::min({room[std::max(hop - 1, 0)], room[hop], room[std::min(hop + 1, in.hops - 1)]});
        };
        const float middle = lowest(h);
        const float head = 0.5F * (lowest(h - 1) + middle);
        const float tail = 0.5F * (middle + lowest(h + 1));
        for (int i = 0; i < kHop; ++i) {
            const float t = static_cast<float>(i) / static_cast<float>(kHop / 2);
            y[i] += x[i] * (t < 1.0F ? head + (middle - head) * t : middle + (tail - middle) * (t - 1.0F));
        }
    }
    return leave(false);
}

}  // namespace whale_uvb
