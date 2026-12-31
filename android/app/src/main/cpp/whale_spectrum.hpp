/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>
#include <cstring>
#include <utility>

#include "whale_f64x2.hpp"

/**
 * T-226：两种频谱前端，和 AstraF0.kt 的 AstraMel、KaldiFbank.kt 是同一套公式。
 *
 * - 每个对象自带全部内存：建的时候算好窗、旋转因子和滤组，之后不再分配。一个对象同一时间只许一条线程用，
 *   两条线程各建各的，互相没有任何共用的东西。
 * - 全程双精度，两帧实数拼成一次复数变换：向量的低位一路是前一帧，高位一路是后一帧。
 *   安静处的频点比最响的低一百多分贝，单精度的变换在那里只剩舍入噪声，取完对数会差出好几个百分点。
 * - 输入里有不是数的，结果也不是数，不会被下限盖住。
 */
namespace whale_spectrum {

using whale_simd::F64x2;

inline constexpr double kPi = 3.14159265358979323846;

/**
 * N 点复数正变换（2 的幂）：基 4，最后剩一级 2 点的就补一级。换着两块内存写，不用倒位序。
 * 一个向量放一个复数 {实部, 虚部}。
 */
template <int N>
class Fourier {
    static_assert(N >= 4 && (N & (N - 1)) == 0, "长度必须是 2 的幂");

public:
    Fourier() noexcept {
        for (std::size_t k = 0; k < turns_.size(); ++k) {
            const double angle = -2.0 * kPi * static_cast<double>(k) / N;
            turns_[k] = {std::cos(angle), std::sin(angle)};
        }
    }

    /** 变换 from；两块都会被写，返回结果落在哪一块。 */
    F64x2* run(F64x2* from, F64x2* spare) const noexcept {
        int length = N;
        int stride = 1;
        for (; length >= 4; length /= 4, stride *= 4) {
            for (int p = 0; p < length / 4; ++p) four(from + stride * p, spare + 4 * stride * p, stride, p);
            std::swap(from, spare);
        }
        if (length == 2) {
            for (int q = 0; q < stride; ++q) {
                spare[q] = from[q] + from[q + stride];
                spare[q + stride] = from[q] - from[q + stride];
            }
            std::swap(from, spare);
        }
        return from;
    }

private:
    /** 复数乘以一个旋转因子。 */
    static F64x2 turned(F64x2 z, F64x2 turn) noexcept {
        return whale_simd::timesLow(z, turn) + whale_simd::timesHigh(quarter(z), turn);
    }

    /** 乘以虚数单位。 */
    static F64x2 quarter(F64x2 z) noexcept { return whale_simd::negateLow(whale_simd::swapped(z)); }

    void four(const F64x2* from, F64x2* to, int stride, int p) const noexcept {
        constexpr int kApart = N / 4;
        if (p == 0) {
            // 旋转因子都是 1，不用乘。
            for (int q = 0; q < stride; ++q) {
                const F64x2 a = from[q], b = from[q + kApart], c = from[q + 2 * kApart], d = from[q + 3 * kApart];
                const F64x2 even = a + c, odd = a - c, sum = b + d, turn = quarter(b - d);
                to[q] = even + sum;
                to[q + stride] = odd - turn;
                to[q + 2 * stride] = even - sum;
                to[q + 3 * stride] = odd + turn;
            }
            return;
        }
        const F64x2 once = turnAt(p * stride), twice = turnAt(2 * p * stride), thrice = turnAt(3 * p * stride);
        for (int q = 0; q < stride; ++q) {
            const F64x2 a = from[q], b = from[q + kApart], c = from[q + 2 * kApart], d = from[q + 3 * kApart];
            const F64x2 even = a + c, odd = a - c, sum = b + d, turn = quarter(b - d);
            to[q] = even + sum;
            to[q + stride] = turned(odd - turn, once);
            to[q + 2 * stride] = turned(even - sum, twice);
            to[q + 3 * stride] = turned(odd + turn, thrice);
        }
    }

    F64x2 turnAt(int k) const noexcept { return whale_simd::load(turns_[static_cast<std::size_t>(k)].data()); }

    /** 第 k 个是 exp(−2πik/N)；最多用到 3N/4。 */
    std::array<std::array<double, 2>, 3 * N / 4> turns_{};
};

/** 两帧实数拼着做的变换里，第 k 个频点的功率：{前一帧, 后一帧}。 */
template <int N>
inline F64x2 powerAt(const F64x2* spectrum, int k) noexcept {
    const F64x2 here = spectrum[k];
    const F64x2 mirror = spectrum[(N - k) & (N - 1)];
    const F64x2 sum = here + mirror;
    const F64x2 rest = whale_simd::swapped(here - mirror);
    return (sum * sum + rest * rest) * whale_simd::splat(0.25);
}

/** 一组三角滤波器，每条只存不为零的一段。一个频点最多落在相邻两条上，所以总数不超过两倍频点数。 */
template <int Bands, int Points>
class FilterBank {
public:
    /** weightOf(band, point) 给出份量；不大于零的不存。 */
    template <typename Weight>
    void build(Weight&& weightOf) noexcept {
        std::size_t used = 0;
        for (int band = 0; band < Bands; ++band) {
            Row& row = rows_[static_cast<std::size_t>(band)];
            row = {0, 0, static_cast<int>(used)};
            for (int point = 0; point < Points; ++point) {
                const double weight = weightOf(band, point);
                if (!(weight > 0.0) || used == weights_.size()) continue;
                if (row.count == 0) row.first = point;
                weights_[used++] = weight;
                ++row.count;
            }
        }
    }

    F64x2 sum(const F64x2* values, int band) const noexcept {
        const Row row = rows_[static_cast<std::size_t>(band)];
        const F64x2* value = values + row.first;
        const double* weight = weights_.data() + row.at;
        F64x2 total = whale_simd::splat(0.0);
        for (int i = 0; i < row.count; ++i) total = total + value[i] * whale_simd::splat(weight[i]);
        return total;
    }

private:
    struct Row {
        int first;
        int count;
        int at;
    };
    std::array<Row, Bands> rows_{};
    std::array<double, 2 * Points> weights_{};
};

/** 有不正常的数（非数、无穷大）就交给系统的 log，让它照规矩传下去。 */
inline F64x2 logOf(F64x2 v) noexcept {
    constexpr double kHuge = 1e300;
    if (whale_simd::low(v) < kHuge && whale_simd::high(v) < kHuge) return whale_simd::naturalLog(v);
    const double both[2] = {std::log(whale_simd::low(v)), std::log(whale_simd::high(v))};
    return whale_simd::load(both);
}

/** 清零，而且不许编译器以为没人再读就省掉。 */
inline void forget(void* data, std::size_t bytes) noexcept {
    std::memset(data, 0, bytes);
    __asm__ __volatile__("" : : "r"(data) : "memory");
}

/**
 * AstraF0 的对数梅尔谱（astra-mel-v1）：16 kHz，1024 点周期汉宁窗，每 160 点一帧，居中、两头镜像 512 点，
 * 幅度 sqrt(re² + im² + 1e-6)，128 条 Slaney 滤波器 20–8000 Hz，ln(max(·, 1e-5))。
 */
class AstraMel {
public:
    static constexpr int kBands = 128;
    static constexpr int kHop = 160;
    static constexpr int kWindow = 1024;
    /** 一批最多这么多帧，必须是偶数。实时的一窗 103 帧，一批就完。 */
    static constexpr int kBatch = 104;

    static constexpr int frames(int samples) noexcept { return samples / kHop + 1; }

    AstraMel() noexcept {
        for (std::size_t i = 0; i < hann_.size(); ++i) {
            hann_[i] = 0.5 - 0.5 * std::cos(2.0 * kPi * static_cast<double>(i) / kWindow);
        }
        buildBank();
    }

    /**
     * 算一整段，返回帧数。长录音一批一批算，用多少内存和录音长短无关。
     * read(from, count, to)：把原始样本 [from, from + count) 抄到 to；
     * write(first, count, mel)：从第 first 帧起的 count 帧算好了，第 m 带第 j 帧在 mel[m × count + j]。
     */
    template <typename Read, typename Write>
    int run(int samples, Read&& read, Write&& write) noexcept {
        const int total = frames(samples);
        for (int first = 0; first < total; first += kBatch) {
            const int count = std::min(kBatch, total - first);
            lay(samples, first * kHop - kWindow / 2, (count - 1) * kHop + kWindow, read);
            for (int j = 0; j < count; j += 2) pair(j, count);
            write(first, count, mel_.data());
        }
        return total;
    }

private:
    static constexpr int kPoints = kWindow / 2 + 1;

    /** 把从 at 起的 count 个样本摆进 laid_。不到 513 个的先在后面补零，再两头镜像，最边上那个不重复。 */
    template <typename Read>
    void lay(int samples, int at, int count, Read&& read) noexcept {
        const int length = std::max(samples, kPoints);
        const int end = at + count;
        float* const to = laid_.data();
        const auto copy = [&](int from, int n, float* into) {
            const int real = std::clamp(samples - from, 0, n);
            if (real > 0) read(from, real, into);
            std::fill(into + real, into + n, 0.0F);
        };
        const int before = std::clamp(-at, 0, count);
        if (before > 0) {
            copy(-at - before + 1, before, to);
            std::reverse(to, to + before);
        }
        const int after = std::clamp(end - length, 0, count);
        if (after > 0) {
            // 第 length 个样本照回来是第 length − 2 个。
            copy(2 * (length - 1) - (end - 1), after, to + count - after);
            std::reverse(to + count - after, to + count);
        }
        if (count > before + after) copy(at + before, count - before - after, to + before);
    }

    /** 第 j 和 j + 1 帧。最后落单的一帧自己和自己拼，只取一半。 */
    void pair(int j, int count) noexcept {
        const float* const one = laid_.data() + j * kHop;
        const bool both = j + 1 < count;
        const float* const other = both ? one + kHop : one;
        for (int i = 0; i < kWindow; i += 2) {
            F64x2 first, second;
            whale_simd::widen(one + i, other + i, first, second);
            const F64x2 window = whale_simd::load(hann_.data() + i);
            left_[static_cast<std::size_t>(i)] = whale_simd::timesLow(first, window);
            left_[static_cast<std::size_t>(i) + 1] = whale_simd::timesHigh(second, window);
        }
        const F64x2* const spectrum = fourier_.run(left_.data(), right_.data());
        F64x2* const magnitude = spectrum == left_.data() ? right_.data() : left_.data();
        const F64x2 least = whale_simd::splat(1e-6);
        for (int k = 0; k < kPoints; ++k) {
            magnitude[k] = whale_simd::squareRoot(powerAt<kWindow>(spectrum, k) + least);
        }
        for (int m = 0; m < kBands; ++m) {
            const F64x2 v = logOf(whale_simd::atLeast(bank_.sum(magnitude, m), 1e-5));
            float* const to = mel_.data() + m * count + j;
            if (both) {
                whale_simd::narrow(v, to);
            } else {
                *to = static_cast<float>(whale_simd::low(v));
            }
        }
    }

    /** 和 F0FrontEnds.kt 的 SlaneyBank(20.0) 同一套算法：Slaney 刻度，按面积归一化。 */
    void buildBank() noexcept {
        constexpr double kLinear = 200.0 / 3.0;
        constexpr double kKneeHz = 1000.0;
        constexpr double kKneeMel = kKneeHz / kLinear;
        const double step = std::log(6.4) / 27.0;
        const auto toMel = [&](double hz) {
            return hz >= kKneeHz ? kKneeMel + std::log(hz / kKneeHz) / step : hz / kLinear;
        };
        const auto toHz = [&](double mel) {
            return mel >= kKneeMel ? kKneeHz * std::exp(step * (mel - kKneeMel)) : kLinear * mel;
        };
        const double lowest = toMel(20.0);
        const double highest = toMel(8000.0);
        std::array<double, kBands + 2> edge{};
        for (std::size_t i = 0; i < edge.size(); ++i) {
            edge[i] = toHz(lowest + (highest - lowest) * static_cast<double>(i) / (kBands + 1));
        }
        bank_.build([&](int band, int point) {
            const auto b = static_cast<std::size_t>(band);
            const double hz = point * 8000.0 / (kPoints - 1);
            const double rise = (hz - edge[b]) / (edge[b + 1] - edge[b]);
            const double fall = (edge[b + 2] - hz) / (edge[b + 2] - edge[b + 1]);
            return std::min(rise, fall) * 2.0 / (edge[b + 2] - edge[b]);
        });
    }

    Fourier<kWindow> fourier_;
    FilterBank<kBands, kPoints> bank_;
    std::array<double, kWindow> hann_{};
    std::array<F64x2, kWindow> left_{};
    std::array<F64x2, kWindow> right_{};
    std::array<float, (kBatch - 1) * kHop + kWindow> laid_{};
    std::array<float, static_cast<std::size_t>(kBands) * kBatch> mel_{};
};

/**
 * CAM++ 的频谱（kaldi80-v1）：16 kHz，正好 1.5 秒；25 毫秒一帧、每 10 毫秒一帧，两头不补；
 * 去直流，预加重 0.97，Povey 窗，512 点功率谱，80 个梅尔频带 20 Hz–8 kHz，取对数，每带减掉整窗平均。
 */
class KaldiFbank {
public:
    static constexpr int kSamples = 24'000;
    static constexpr int kFrames = 148;
    static constexpr int kBands = 80;

    KaldiFbank() noexcept {
        for (std::size_t i = 0; i < window_.size(); ++i) {
            window_[i] = std::pow(0.5 - 0.5 * std::cos(2.0 * kPi * static_cast<double>(i) / (kFrame - 1)), 0.85);
        }
        const auto mel = [](double hz) { return 1127.0 * std::log(1.0 + hz / 700.0); };
        const double lowest = mel(20.0);
        const double step = (mel(kRate / 2.0) - lowest) / (kBands + 1);
        // 第 k 个频点落在第几条的上坡（整数部分）、坡上哪儿（小数部分）；同时在前一条的下坡上。
        bank_.build([&](int band, int point) {
            const double place = (mel(point * kRate / kLength) - lowest) / step;
            if (place <= 0.0) return 0.0;
            const double whole = std::floor(place);
            if (whole == band) return place - whole;
            return whole == band + 1 ? 1.0 - (place - whole) : 0.0;
        });
    }

    ~KaldiFbank() { wipe(); }
    KaldiFbank(const KaldiFbank&) = delete;
    KaldiFbank& operator=(const KaldiFbank&) = delete;

    /** 声音先放到这里，kSamples 个。 */
    float* samples() noexcept { return samples_.data(); }
    /** 结果在这里，一帧 kBands 个数，共 kFrames 帧。 */
    const float* features() const noexcept { return features_.data(); }

    void run() noexcept {
        total_.fill(whale_simd::splat(0.0));
        for (int j = 0; j < kFrames; j += 2) pair(j);
        std::array<double, kBands> mean{};
        for (std::size_t b = 0; b < mean.size(); ++b) {
            mean[b] = (whale_simd::low(total_[b]) + whale_simd::high(total_[b])) / kFrames;
        }
        for (int j = 0; j < kFrames; ++j) {
            float* const row = features_.data() + j * kBands;
            for (int b = 0; b < kBands; b += 2) {
                whale_simd::narrow(whale_simd::widen(row + b) - whale_simd::load(mean.data() + b), row + b);
            }
        }
    }

    /** 听过的声音和算出来的谱都擦掉。 */
    void wipe() noexcept {
        forget(samples_.data(), sizeof samples_);
        forget(features_.data(), sizeof features_);
        forget(left_.data(), sizeof left_);
        forget(right_.data(), sizeof right_);
        forget(logs_.data(), sizeof logs_);
        forget(total_.data(), sizeof total_);
    }

private:
    static constexpr double kRate = 16'000.0;
    static constexpr int kFrame = 400;
    static constexpr int kHop = 160;
    static constexpr int kLength = 512;
    static constexpr int kPoints = kLength / 2;
    static_assert(kFrame % 4 == 0 && kFrames % 2 == 0 && kBands % 2 == 0);
    static_assert((kFrames - 1) * kHop + kFrame <= kSamples && kFrames * kHop + kFrame > kSamples);

    void pair(int j) noexcept {
        load(samples_.data() + j * kHop, samples_.data() + (j + 1) * kHop);
        const F64x2* const spectrum = fourier_.run(left_.data(), right_.data());
        F64x2* const power = spectrum == left_.data() ? right_.data() : left_.data();
        for (int k = 0; k < kPoints; ++k) power[k] = powerAt<kLength>(spectrum, k);
        for (int b = 0; b < kBands; ++b) {
            const auto at = static_cast<std::size_t>(b);
            logs_[at] = logOf(whale_simd::atLeast(bank_.sum(power, b), 1.1920928955078125e-07));
            total_[at] = total_[at] + logs_[at];
        }
        float* const one = features_.data() + j * kBands;
        for (int b = 0; b < kBands; b += 2) {
            const F64x2 here = logs_[static_cast<std::size_t>(b)];
            const F64x2 next = logs_[static_cast<std::size_t>(b) + 1];
            whale_simd::narrow(whale_simd::zipLow(here, next), one + b);
            whale_simd::narrow(whale_simd::zipHigh(here, next), one + kBands + b);
        }
    }

    void load(const float* one, const float* other) noexcept {
        std::array<F64x2, 4> sums{};
        for (int i = 0; i < kFrame; i += 4) {
            F64x2 a, b, c, d;
            whale_simd::widen(one + i, other + i, a, b);
            whale_simd::widen(one + i + 2, other + i + 2, c, d);
            sums[0] = sums[0] + a;
            sums[1] = sums[1] + b;
            sums[2] = sums[2] + c;
            sums[3] = sums[3] + d;
        }
        const F64x2 level = ((sums[0] + sums[1]) + (sums[2] + sums[3])) / whale_simd::splat(kFrame);
        const F64x2 share = whale_simd::splat(0.97);
        F64x2 a, b;
        whale_simd::widen(one, other, a, b);
        F64x2 before = a - level;
        for (int i = 0; i < kFrame; i += 2) {
            whale_simd::widen(one + i, other + i, a, b);
            const F64x2 first = a - level;
            const F64x2 second = b - level;
            const F64x2 window = whale_simd::load(window_.data() + i);
            const auto at = static_cast<std::size_t>(i);
            left_[at] = whale_simd::timesLow(first - share * before, window);
            left_[at + 1] = whale_simd::timesHigh(second - share * first, window);
            before = second;
        }
        std::fill(left_.begin() + kFrame, left_.end(), whale_simd::splat(0.0));
    }

    Fourier<kLength> fourier_;
    FilterBank<kBands, kPoints> bank_;
    std::array<double, kFrame> window_{};
    std::array<F64x2, kLength> left_{};
    std::array<F64x2, kLength> right_{};
    std::array<F64x2, kBands> logs_{};
    std::array<F64x2, kBands> total_{};
    std::array<float, kSamples> samples_{};
    std::array<float, static_cast<std::size_t>(kFrames) * kBands> features_{};
};

}  // namespace whale_spectrum
