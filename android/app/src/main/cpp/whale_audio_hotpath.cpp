/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
#include "whale_audio_hotpath.hpp"

#include <algorithm>
#include <cmath>
#include <cstddef>
#include <cstring>

namespace whale_hotpath {
namespace {

/**
 * 两路 double 向量：arm64 编成 NEON（v.2d），x86_64 编成 SSE2。同一份源码、同样的 IEEE 语义，
 * CI 在主机上与 Kotlin 对照的就是真机跑的这段代码，不依赖编译器会不会自动向量化。
 */
typedef double F64x2 __attribute__((vector_size(16)));
/** 四路 float 向量，用途与语义同上。 */
typedef float F32x4 __attribute__((vector_size(16)));

/** 一次并行计算的相邻位移数。 */
constexpr int kLanes = 8;
/** 重采样一次并行计算的输出点数。 */
constexpr int kPoints = 4;
constexpr double kEnergyFloor = 1e-12;

constexpr double kMinRatio = 1.0 / 64.0;
constexpr double kMaxRatio = 64.0;
/** 时间轴最多允许落后这么多源样本；正常情况下不会落后。 */
constexpr double kMaxCatchUp = 65536.0;

inline F64x2 load2(const double* p) noexcept {
    F64x2 v;
    std::memcpy(&v, p, sizeof v);
    return v;
}

inline F32x4 load4(const float* p) noexcept {
    F32x4 v;
    std::memcpy(&v, p, sizeof v);
    return v;
}

inline void copySamples(float* to, const float* from, int count) noexcept {
    if (count > 0) std::memcpy(to, from, static_cast<std::size_t>(count) * sizeof(float));
}

/**
 * 三次（与 RvcResampler.catmullRom 同一个表达式、同样的运算次序）或线性插值。
 * V = float 算一个点，V = F32x4 四个点各算各的；同一条公式，两种走法的舍入因此相同。
 */
template <typename V>
inline V interpolate(bool cubic, V y0, V y1, V y2, V y3, V t) noexcept {
    if (!cubic) return y1 + (y2 - y1) * t;
    return y1 + 0.5F * t * (y2 - y0 + t * (2.0F * y0 - 5.0F * y1 + 4.0F * y2 - y3 +
                                           t * (3.0F * (y1 - y2) + y3 - y0)));
}

/** 一个输出点取哪四个源样本：窗口起点在 source 里的下标（负数 = 还在历史样本里）与窗口内的相对位置。 */
struct Point {
    int first;
    float t;
};

/** @param r 插值点在「3 个历史样本 + 本块」里的位置 */
inline Point locate(double r) noexcept {
    const int k = static_cast<int>(r);
    return {k - 1 - kHistory, static_cast<float>(r - static_cast<double>(k))};
}

/** 四个输出点一起算：各取自己的四点窗口，转置成 y0..y3 四列后并行求值。四个窗口都必须完全落在 source 里。 */
inline F32x4 interpolateFour(const float* source, bool cubic, Point a, Point b, Point c, Point d) noexcept {
    const F32x4 wa = load4(source + a.first);
    const F32x4 wb = load4(source + b.first);
    const F32x4 wc = load4(source + c.first);
    const F32x4 wd = load4(source + d.first);
    const F32x4 ab01 = __builtin_shufflevector(wa, wb, 0, 4, 1, 5);
    const F32x4 ab23 = __builtin_shufflevector(wa, wb, 2, 6, 3, 7);
    const F32x4 cd01 = __builtin_shufflevector(wc, wd, 0, 4, 1, 5);
    const F32x4 cd23 = __builtin_shufflevector(wc, wd, 2, 6, 3, 7);
    const F32x4 y0 = __builtin_shufflevector(ab01, cd01, 0, 1, 4, 5);
    const F32x4 y1 = __builtin_shufflevector(ab01, cd01, 2, 3, 6, 7);
    const F32x4 y2 = __builtin_shufflevector(ab23, cd23, 0, 1, 4, 5);
    const F32x4 y3 = __builtin_shufflevector(ab23, cd23, 2, 3, 6, 7);
    const F32x4 t = {a.t, b.t, c.t, d.t};
    return interpolate(cubic, y0, y1, y2, y3, t);
}

/**
 * 8 个相邻位移的互相关与能量同时累加：每个位移独占一路，路内按 i 递增求和，
 * 与「逐个位移、逐个样本」的参考实现舍入完全相同。读取 window[0, n + kLanes − 1)。
 */
inline void correlateLanes(const double* reference, const double* window, int n,
                           double (&dot)[kLanes], double (&energy)[kLanes]) noexcept {
    F64x2 d0{}, d1{}, d2{}, d3{};
    F64x2 e0{}, e1{}, e2{}, e3{};
    for (int i = 0; i < n; ++i) {
        const F64x2 r = {reference[i], reference[i]};
        const F64x2 v0 = load2(window + i);
        const F64x2 v1 = load2(window + i + 2);
        const F64x2 v2 = load2(window + i + 4);
        const F64x2 v3 = load2(window + i + 6);
        d0 += r * v0;
        d1 += r * v1;
        d2 += r * v2;
        d3 += r * v3;
        e0 += v0 * v0;
        e1 += v1 * v1;
        e2 += v2 * v2;
        e3 += v3 * v3;
    }
    std::memcpy(dot, &d0, sizeof d0);
    std::memcpy(dot + 2, &d1, sizeof d1);
    std::memcpy(dot + 4, &d2, sizeof d2);
    std::memcpy(dot + 6, &d3, sizeof d3);
    std::memcpy(energy, &e0, sizeof e0);
    std::memcpy(energy + 2, &e1, sizeof e1);
    std::memcpy(energy + 4, &e2, sizeof e2);
    std::memcpy(energy + 6, &e3, sizeof e3);
}

/** 相关度 → 等增益权重（NativeSola.adaptiveAlpha）：NaN 原样传下去，与 Double.coerceIn 相同。 */
inline float equalGainWeight(double correlation) noexcept {
    if (correlation < 0.0) return 0.0F;
    if (correlation > 1.0) return 1.0F;
    return static_cast<float>(correlation);
}

/** out 里已是「本块」的样本，原地与「上一块」交叉淡化。 */
inline void crossfadeInPlace(float* out, const float* previous, const float* gainIn, const float* powerIn,
                             const float* powerOut, float alpha, int n) noexcept {
    const float rest = 1.0F - alpha;
    for (int i = 0; i < n; ++i) {
        const float in = alpha * gainIn[i] + rest * powerIn[i];
        const float fall = alpha * (1.0F - gainIn[i]) + rest * powerOut[i];
        out[i] = previous[i] * fall + out[i] * in;
    }
}

/** NativeSola.correlation：两段前 n 个样本的归一化互相关，能量近零时按同相处理。 */
inline double normalizedCorrelation(const float* a, const float* b, int n) noexcept {
    double dot = 0.0;
    double energyA = 0.0;
    double energyB = 0.0;
    for (int i = 0; i < n; ++i) {
        const double x = static_cast<double>(a[i]);
        const double z = static_cast<double>(b[i]);
        dot += x * z;
        energyA += x * x;
        energyB += z * z;
    }
    if (energyA <= kEnergyFloor || energyB <= kEnergyFloor) return 1.0;
    return dot / std::sqrt(energyA * energyB);
}

inline float rootMean(double sum, int count) noexcept {
    return static_cast<float>(std::sqrt(sum / static_cast<double>(count)));
}

}  // namespace

ResampleResult resample(const float* source, int sourceLength, const float (&history)[kHistory],
                        double ratio, double position, std::int64_t base, bool cubic,
                        float* out, int outCapacity) noexcept {
    const double origin = static_cast<double>(base);
    // 时间轴非有限、倍率离谱或落后太多时交回 Kotlin：既不越界取数，也不在合成线程里长时间空转追赶。
    if (!(ratio >= kMinRatio && ratio <= kMaxRatio) || !(position - origin >= -kMaxCatchUp)) {
        return {kRejected, position};
    }
    const double end = static_cast<double>(sourceLength) + 1.0;
    int count = 0;
    double p = position;
    for (;;) {
        // 插值点 = p − 1（固定晚 1 个源样本），r 是它在「3 个历史样本 + 本块」里的位置。
        const double r = p - origin - 1.0;
        if (r < 1.0) {
            p += ratio;
            continue;
        }
        if (r >= end) break;
        const Point a = locate(r);
        if (a.first >= 0 && outCapacity - count >= kPoints) {
            // 往后 3 个点也还在本块里，就四个一起算。位置仍逐点累加，与参考实现的舍入相同。
            const double p1 = p + ratio;
            const double p2 = p1 + ratio;
            const double p3 = p2 + ratio;
            const double r3 = p3 - origin - 1.0;
            if (r3 < end) {
                const F32x4 y = interpolateFour(source, cubic, a, locate(p1 - origin - 1.0),
                                                locate(p2 - origin - 1.0), locate(r3));
                std::memcpy(out + count, &y, sizeof y);
                count += kPoints;
                p = p3 + ratio;
                continue;
            }
        }
        // 块首（窗口还跨着历史样本）、块尾不足 4 个点、输出快放满：逐点算。
        if (count < outCapacity) {
            const auto at = [&](int j) noexcept { return j < 0 ? history[j + kHistory] : source[j]; };
            out[count++] = interpolate(cubic, at(a.first), at(a.first + 1), at(a.first + 2), at(a.first + 3), a.t);
        }
        p += ratio;
    }
    return {count, p};
}

std::int32_t solaSplice(const SolaBlock& in, float* out) noexcept {
    const int fade = in.fade;
    const int half = in.searchHalf;
    const int windowLength = fade + 2 * half;
    if (windowLength > kMaxSolaWindow) return kRejected;

    double reference[kMaxSolaWindow];
    double referenceEnergy = 0.0;
    for (int i = 0; i < fade; ++i) {
        const double v = static_cast<double>(in.reference[i]);
        reference[i] = v;
        referenceEnergy += v * v;
    }

    int bestShift = 0;
    double bestCorrelation = -2.0;
    if (referenceEnergy > kEnergyFloor) {
        // window[j] = 本块样本 k = j − half；k < 0 落在上一块已缓存的尾巴里。
        double window[kMaxSolaWindow];
        for (int j = 0; j < half; ++j) {
            window[j] = static_cast<double>(in.tail != nullptr ? in.tail[in.overlap - half + j] : in.current[0]);
        }
        for (int j = half; j < windowLength; ++j) window[j] = static_cast<double>(in.current[j - half]);

        const auto consider = [&](int offset, double dot, double energy) noexcept {
            if (energy <= kEnergyFloor) return;
            const double correlation = dot / std::sqrt(referenceEnergy * energy);
            if (correlation > bestCorrelation) {
                bestCorrelation = correlation;
                bestShift = offset - half;
            }
        };
        const int offsets = 2 * half + 1;
        int offset = 0;
        for (; offset + kLanes <= offsets; offset += kLanes) {
            double dot[kLanes];
            double energy[kLanes];
            correlateLanes(reference, window + offset, fade, dot, energy);
            for (int lane = 0; lane < kLanes; ++lane) consider(offset + lane, dot[lane], energy[lane]);
        }
        for (; offset < offsets; ++offset) {
            double dot = 0.0;
            double energy = 0.0;
            for (int i = 0; i < fade; ++i) {
                const double v = window[offset + i];
                dot += reference[i] * v;
                energy += v * v;
            }
            consider(offset, dot, energy);
        }
    }

    // 先放好平移后的本块，再原地淡化开头 fade 个样本。
    const int block = in.block;
    const int ahead = std::max(bestShift, 0);    // 本块从这里开始取
    const int behind = std::max(-bestShift, 0);  // 负位移：开头这么多样本来自上一块尾巴
    const int fromTail = std::min(behind, block);
    if (in.tail != nullptr) {
        copySamples(out, in.tail + in.overlap - behind, fromTail);
    } else {
        std::fill_n(out, fromTail, in.current[0]);
    }
    copySamples(out + fromTail, in.current + ahead, block - fromTail);
    const float alpha = in.adaptive ? equalGainWeight(bestCorrelation) : 1.0F;
    crossfadeInPlace(out, in.reference, in.gainIn, in.powerIn, in.powerOut, alpha, std::min(fade, block));
    return bestShift;
}

void fixedFade(const float* tail, const float* current, const float* gainIn, const float* powerIn,
               const float* powerOut, int block, int overlap, bool adaptive, float* out) noexcept {
    const float alpha = adaptive ? equalGainWeight(normalizedCorrelation(tail, current, overlap)) : 1.0F;
    copySamples(out, current, block);
    crossfadeInPlace(out, tail, gainIn, powerIn, powerOut, alpha, std::min(overlap, block));
}

void frameRms(const float* samples, int length, int frame, float* envelope) noexcept {
    const int fullFrames = length / frame;
    int f = 0;
    // 四帧交错累加：帧与帧互相独立，帧内仍按样本次序求和。
    for (; f + 4 <= fullFrames; f += 4) {
        const float* s0 = samples + f * frame;
        const float* s1 = s0 + frame;
        const float* s2 = s1 + frame;
        const float* s3 = s2 + frame;
        double a0 = 0.0;
        double a1 = 0.0;
        double a2 = 0.0;
        double a3 = 0.0;
        for (int i = 0; i < frame; ++i) {
            const double v0 = static_cast<double>(s0[i]);
            const double v1 = static_cast<double>(s1[i]);
            const double v2 = static_cast<double>(s2[i]);
            const double v3 = static_cast<double>(s3[i]);
            a0 += v0 * v0;
            a1 += v1 * v1;
            a2 += v2 * v2;
            a3 += v3 * v3;
        }
        envelope[f] = rootMean(a0, frame);
        envelope[f + 1] = rootMean(a1, frame);
        envelope[f + 2] = rootMean(a2, frame);
        envelope[f + 3] = rootMean(a3, frame);
    }
    for (int start = f * frame; start < length; start += frame, ++f) {
        const int n = std::min(frame, length - start);
        double sum = 0.0;
        for (int i = 0; i < n; ++i) {
            const double v = static_cast<double>(samples[start + i]);
            sum += v * v;
        }
        envelope[f] = rootMean(sum, n);
    }
}

void applyFrameGains(float* samples, int length, const float* gains, int gainCount, int frame) noexcept {
    const float width = static_cast<float>(frame);
    const float half = width / 2.0F;
    // 第一个不早于「第 i 帧中心」的样本：段内 floor((s − half) / frame) 恒为 i，增益只需在段首取一次。
    const auto center = [frame, length](int i) noexcept {
        const std::int64_t s = ((2 * static_cast<std::int64_t>(i) + 1) * frame + 1) / 2;
        return static_cast<int>(std::min<std::int64_t>(s, length));
    };
    int s = 0;
    for (const int stop = center(0); s < stop; ++s) samples[s] *= gains[0];
    for (int i = 0; i + 1 < gainCount && s < length; ++i) {
        const float from = gains[i];
        const float to = gains[i + 1];
        const float index = static_cast<float>(i);
        for (const int stop = center(i + 1); s < stop; ++s) {
            const float t = (static_cast<float>(s) - half) / width - index;
            samples[s] *= from * (1.0F - t) + to * t;
        }
    }
    const float last = gains[gainCount - 1];
    for (; s < length; ++s) samples[s] *= last;
}

void matchEnvelope(float* samples, int length, const float* inputEnvelope, int inputFrames, float rate,
                   int frame) noexcept {
    constexpr float kFloor = 1e-6F;    // RmsEnvelopeMix.EPS
    constexpr float kMaxGain = 4.0F;   // RmsEnvelopeMix.MAX_GAIN
    float level[kMaxEnvelopeFrames];
    float gains[kMaxEnvelopeFrames];
    frameRms(samples, length, frame, level);
    const int count = std::min(inputFrames, static_cast<int>(frameCount(length, frame)));
    const float mix = std::clamp(rate, 0.0F, 1.0F);
    const double keep = static_cast<double>(1.0F - mix);
    const double undo = static_cast<double>(mix - 1.0F);
    for (int f = 0; f < count; ++f) {
        const double wanted = std::pow(static_cast<double>(std::max(inputEnvelope[f], kFloor)), keep);
        const double actual = std::pow(static_cast<double>(std::max(level[f], kFloor)), undo);
        gains[f] = std::clamp(static_cast<float>(wanted * actual), 0.0F, kMaxGain);
    }
    applyFrameGains(samples, length, gains, count, frame);
}

void applyDecibelRamp(float* samples, int length, const float* frameDb, int frame, float previousDb) noexcept {
    double from = static_cast<double>(previousDb);
    for (int f = 0, start = 0; start < length; ++f, start += frame) {
        const int n = std::min(frame, length - start);
        const double to = static_cast<double>(frameDb[f]);
        const double step = std::pow(10.0, (to - from) / (20.0 * static_cast<double>(n)));
        const double step2 = step * step;
        const double step4 = step2 * step2;
        const double base = std::pow(10.0, from / 20.0);
        // 四路递推，每帧重新起算，误差不跨帧累积。
        double gain[4] = {base * step, base * step2, base * step2 * step, base * step4};
        float* x = samples + start;
        int i = 0;
        for (; i + 4 <= n; i += 4) {
            for (int lane = 0; lane < 4; ++lane) {
                x[i + lane] *= static_cast<float>(gain[lane]);
                gain[lane] *= step4;
            }
        }
        for (int lane = 0; i < n; ++i, ++lane) x[i] *= static_cast<float>(gain[lane]);
        from = to;
    }
}

}  // namespace whale_hotpath
