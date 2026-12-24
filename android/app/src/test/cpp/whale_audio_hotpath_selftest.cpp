/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
// T-122 主机自测（只在单测里编译，不进 APK）：直接跑出货的内核源码，由 AddressSanitizer / UBSan / LeakSanitizer 盯着。
// 每个缓冲都按「合法的最小长度」单独分配，内核多读或多写一个样本就会当场报错退出。
// SOLA 另与逐位移、逐样本的朴素写法对照一遍，作为 Kotlin 对照之外的第二份参考。
#include "whale_audio_hotpath.hpp"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <limits>
#include <vector>

namespace {

namespace hot = whale_hotpath;
using Samples = std::vector<float>;

int checks = 0;

void require(bool ok, const char* what) {
    ++checks;
    if (!ok) {
        std::fprintf(stderr, "FAILED: %s\n", what);
        std::exit(1);
    }
}

bool sameBits(float a, float b) {
    std::uint32_t x = 0;
    std::uint32_t y = 0;
    std::memcpy(&x, &a, sizeof x);
    std::memcpy(&y, &b, sizeof y);
    return x == y;
}

/** 逐位相同，或都是 NaN（NaN 的符号与尾数取决于编译器怎么排操作数，不属于约定）。 */
bool sameValue(float a, float b) { return sameBits(a, b) || (std::isnan(a) && std::isnan(b)); }

bool allFinite(const Samples& v) {
    return std::all_of(v.begin(), v.end(), [](float x) { return std::isfinite(x); });
}

std::uint64_t state = 0x9E3779B97F4A7C15ULL;

float uniform() {
    state ^= state << 13;
    state ^= state >> 7;
    state ^= state << 17;
    return static_cast<float>(static_cast<double>(state >> 40) / 8388608.0 - 1.0);
}

enum class Kind { kNoise, kTone, kSilence, kDc, kTiny, kNan, kInfinite };

Samples make(int n, Kind kind) {
    Samples v(static_cast<std::size_t>(n));
    const float phase = uniform() * 3.0F;
    for (int i = 0; i < n; ++i) {
        float x = 0.0F;
        switch (kind) {
            case Kind::kNoise: x = 0.5F * uniform(); break;
            case Kind::kTone: x = 0.4F * std::sin(static_cast<float>(i) * 0.031F + phase); break;
            case Kind::kSilence: x = 0.0F; break;
            case Kind::kDc: x = 0.25F; break;
            case Kind::kTiny: x = 1.0e-42F; break;
            case Kind::kNan: x = i % 7 == 3 ? std::numeric_limits<float>::quiet_NaN() : 0.1F * uniform(); break;
            case Kind::kInfinite: x = i % 11 == 5 ? std::numeric_limits<float>::infinity() : 0.1F * uniform(); break;
        }
        v[static_cast<std::size_t>(i)] = x;
    }
    return v;
}

constexpr Kind kKinds[] = {Kind::kNoise, Kind::kTone, Kind::kSilence, Kind::kDc,
                           Kind::kTiny,  Kind::kNan,  Kind::kInfinite};

bool finiteKind(Kind kind) { return kind != Kind::kNan && kind != Kind::kInfinite; }

void checkResample(int n, double ratio, bool cubic, Kind kind) {
    const Samples source = make(n, kind);
    const float history[hot::kHistory] = {0.1F, -0.2F, 0.3F};
    const int roomy = static_cast<int>(static_cast<double>(n) / ratio) + 8;
    Samples wide(static_cast<std::size_t>(roomy), -9.0F);
    // 正常续块时插值点落在本块第一个源样本附近：base = 100，position 从 base + 2 起。
    const std::int64_t base = 100;
    const double position = 102.0 + 0.37 * ratio;
    const hot::ResampleResult full =
        hot::resample(source.data(), n, history, ratio, position, base, cubic, wide.data(), roomy);
    require(full.count >= 0 && full.count <= roomy, "resample count");
    require(full.position - static_cast<double>(base) - 1.0 >= static_cast<double>(n) + 1.0, "resample consumed the block");
    if (finiteKind(kind)) require(allFinite(wide), "resample finite");
    for (int i = full.count; i < roomy; ++i) require(sameBits(wide[static_cast<std::size_t>(i)], -9.0F), "resample wrote past count");
    // 输出恰好够、截在四个一组的中间、只放得下一个：只截断，不越界，时间轴照常推进。
    // 截断处附近改走逐点计算，已写出的样本必须与四个一组算出来的相同。
    for (const int cap : {full.count, full.count - 1, full.count - 2, full.count - 3, full.count - 6, 1}) {
        if (cap < 1) continue;
        Samples exact(static_cast<std::size_t>(cap));
        const hot::ResampleResult cut =
            hot::resample(source.data(), n, history, ratio, position, base, cubic, exact.data(), cap);
        require(cut.count == std::min(cap, full.count), "resample truncated count");
        for (int i = 0; i < cut.count; ++i) {
            const auto at = static_cast<std::size_t>(i);
            require(sameValue(exact[at], wide[at]), "resample grouped and pointwise samples agree");
        }
        require(!(cut.position < full.position) && !(cut.position > full.position), "resample timeline");
    }
}

struct SolaCase {
    int block;
    int fade;
    int half;
    int overlap;
};

void checkSola(const SolaCase& c, bool withTail, bool adaptive, Kind kind) {
    const Samples reference = make(c.fade, kind);
    const Samples tail = make(c.overlap, kind);
    const Samples current = make(c.block + c.overlap, kind);
    Samples gainIn(static_cast<std::size_t>(c.fade));
    Samples powerIn(gainIn.size());
    Samples powerOut(gainIn.size());
    for (int i = 0; i < c.fade; ++i) {
        const double x = (static_cast<double>(i) + 0.5) / static_cast<double>(c.fade);
        gainIn[static_cast<std::size_t>(i)] = static_cast<float>(0.5 - 0.5 * std::cos(3.141592653589793 * x));
        powerIn[static_cast<std::size_t>(i)] = static_cast<float>(std::sin(1.5707963267948966 * x));
        powerOut[static_cast<std::size_t>(i)] = static_cast<float>(std::cos(1.5707963267948966 * x));
    }
    Samples out(static_cast<std::size_t>(c.block));
    hot::SolaBlock in{};
    in.reference = reference.data();
    in.tail = withTail ? tail.data() : nullptr;
    in.current = current.data();
    in.gainIn = gainIn.data();
    in.powerIn = powerIn.data();
    in.powerOut = powerOut.data();
    in.block = c.block;
    in.fade = c.fade;
    in.searchHalf = c.half;
    in.overlap = c.overlap;
    in.adaptive = adaptive;
    const std::int32_t shift = hot::solaSplice(in, out.data());

    const auto at = [&](int k) {
        if (k >= 0) return current[static_cast<std::size_t>(k)];
        return withTail ? tail[static_cast<std::size_t>(c.overlap + k)] : current[0];
    };
    double referenceEnergy = 0.0;
    for (const float v : reference) referenceEnergy += static_cast<double>(v) * static_cast<double>(v);
    int bestShift = 0;
    double best = -2.0;
    if (referenceEnergy > 1e-12) {
        for (int d = -c.half; d <= c.half; ++d) {
            double dot = 0.0;
            double energy = 0.0;
            for (int i = 0; i < c.fade; ++i) {
                const double v = static_cast<double>(at(i + d));
                dot += static_cast<double>(reference[static_cast<std::size_t>(i)]) * v;
                energy += v * v;
            }
            if (energy <= 1e-12) continue;
            const double corr = dot / std::sqrt(referenceEnergy * energy);
            if (corr > best) {
                best = corr;
                bestShift = d;
            }
        }
    }
    require(shift == bestShift, "sola shift equals the naive search");
    const float alpha = adaptive ? static_cast<float>(std::min(1.0, std::max(0.0, best))) : 1.0F;
    for (int i = 0; i < c.block; ++i) {
        const auto k = static_cast<std::size_t>(i);
        float expected = at(i + shift);
        if (i < c.fade) {
            const float wIn = alpha * gainIn[k] + (1.0F - alpha) * powerIn[k];
            const float wOut = alpha * (1.0F - gainIn[k]) + (1.0F - alpha) * powerOut[k];
            expected = reference[k] * wOut + expected * wIn;
        }
        require(sameBits(out[k], expected) || (std::isnan(out[k]) && std::isnan(expected)), "sola sample");
    }
    if (finiteKind(kind)) require(allFinite(out), "sola finite");
}

void checkFixedFade(int block, int overlap, bool adaptive, Kind kind) {
    const Samples tail = make(overlap, kind);
    const Samples current = make(block + overlap, kind);
    const Samples ramp(static_cast<std::size_t>(overlap), 0.5F);
    Samples out(static_cast<std::size_t>(block));
    hot::fixedFade(tail.data(), current.data(), ramp.data(), ramp.data(), ramp.data(), block, overlap, adaptive, out.data());
    for (int i = overlap; i < block; ++i) {
        const auto k = static_cast<std::size_t>(i);
        require(sameBits(out[k], current[k]) || std::isnan(out[k]), "fixed fade passes the rest through");
    }
    if (finiteKind(kind)) require(allFinite(out), "fixed fade finite");
}

/** T-130 合并内核 = 三步连做；输入包络可以比输出短，也可以比输出长（多出来的不看）。 */
void checkMatchEnvelope(const Samples& samples, int frame, const Samples& envelope, bool finite) {
    const int length = static_cast<int>(samples.size());
    const int frames = static_cast<int>(envelope.size());
    for (const int count : {frames, 1, frames + 3}) {
        Samples wanted = make(count, Kind::kNoise);
        for (float& v : wanted) v = std::fabs(v);
        for (const float rate : {-0.5F, 0.0F, 0.35F, 0.9F, 1.0F}) {
            Samples actual = samples;
            hot::matchEnvelope(actual.data(), length, wanted.data(), count, rate, frame);
            const int used = std::min(count, frames);
            Samples gains(static_cast<std::size_t>(used));
            const float mix = std::min(1.0F, std::max(0.0F, rate));
            for (std::size_t f = 0; f < gains.size(); ++f) {
                const double in = std::pow(static_cast<double>(std::max(wanted[f], 1.0e-6F)), static_cast<double>(1.0F - mix));
                const double out = std::pow(static_cast<double>(std::max(envelope[f], 1.0e-6F)), static_cast<double>(mix - 1.0F));
                const float gain = static_cast<float>(in * out);
                gains[f] = gain > 4.0F ? 4.0F : gain;
            }
            Samples expected = samples;
            hot::applyFrameGains(expected.data(), length, gains.data(), used, frame);
            for (std::size_t i = 0; i < expected.size(); ++i) require(sameValue(actual[i], expected[i]), "combined envelope match");
            if (finite) require(allFinite(actual), "combined envelope match finite");
        }
    }
}

void checkEnvelope(int length, int frame, Kind kind) {
    const Samples samples = make(length, kind);
    const int frames = (length + frame - 1) / frame;
    Samples envelope(static_cast<std::size_t>(frames), -1.0F);
    hot::frameRms(samples.data(), length, frame, envelope.data());
    if (finiteKind(kind)) {
        require(allFinite(envelope), "rms finite");
        for (const float v : envelope) require(v >= 0.0F, "rms written for every frame");
    }
    const Samples gains = make(frames, Kind::kNoise);
    for (const int count : {frames, 1}) {
        Samples mixed = samples;
        const Samples table(gains.begin(), gains.begin() + count);
        hot::applyFrameGains(mixed.data(), length, table.data(), count, frame);
        if (finiteKind(kind)) require(allFinite(mixed), "frame gains finite");
    }
    if (frames <= hot::kMaxEnvelopeFrames) checkMatchEnvelope(samples, frame, envelope, finiteKind(kind));
    Samples ramp = make(frames, Kind::kNoise);
    for (float& v : ramp) v *= 12.0F;  // −6 .. +6 dB
    Samples smoothed = samples;
    hot::applyDecibelRamp(smoothed.data(), length, ramp.data(), frame, -1.5F);
    if (finiteKind(kind)) require(allFinite(smoothed), "decibel ramp finite");
    const Samples flat(static_cast<std::size_t>(frames), 0.0F);
    Samples untouched = samples;
    hot::applyDecibelRamp(untouched.data(), length, flat.data(), frame, 0.0F);
    for (std::size_t i = 0; i < untouched.size(); ++i) {
        require(sameBits(untouched[i], samples[i]) || std::isnan(samples[i]), "0 dB leaves samples untouched");
    }
}

void checkRejections() {
    const Samples source = make(16, Kind::kNoise);
    const float history[hot::kHistory] = {};
    Samples out(64, 7.0F);
    const double nan = std::numeric_limits<double>::quiet_NaN();
    const double ratios[] = {0.0, -1.0, nan, 1.0e-9, 1.0e9};
    for (const double ratio : ratios) {
        require(hot::resample(source.data(), 16, history, ratio, 2.0, 0, true, out.data(), 64).count == hot::kRejected, "ratio rejected");
    }
    require(hot::resample(source.data(), 16, history, 0.8, nan, 0, true, out.data(), 64).count == hot::kRejected, "NaN position rejected");
    require(hot::resample(source.data(), 16, history, 0.8, 0.0, 1LL << 40, true, out.data(), 64).count == hot::kRejected, "far behind rejected");
    // 位置在本块之后（含无穷大）：一个样本都不产出，也不越界取数。
    require(hot::resample(source.data(), 16, history, 0.8, 1.0e300, 0, true, out.data(), 64).count == 0, "far ahead yields nothing");
    hot::SolaBlock wide{};
    wide.fade = hot::kMaxSolaWindow;
    wide.searchHalf = 1;
    require(hot::solaSplice(wide, out.data()) == hot::kRejected, "oversized search window rejected");
    for (const float v : out) require(sameBits(v, 7.0F), "rejected calls never write");
}

}  // namespace

int main() {
    for (const Kind kind : kKinds) {
        for (const int n : {1, 2, 3, 4, 5, 6, 7, 8, 9, 13, 480, 1600}) {
            for (const double ratio : {40.0 / 48.0, 32.0 / 48.0, 44.1 / 48.0, 8.0 / 48.0, 4.0}) {
                checkResample(n, ratio, true, kind);
                checkResample(n, ratio, false, kind);
            }
        }
        const SolaCase cases[] = {
            {14400, 1584, 408, 2400},                      // 出货参数，标准档
            {1920, 1920, 240, 2400}, {960, 48, 16, 80},    // 旧参数与小窗口
            {3, 7, 0, 7}, {1, 1, 0, 1}, {5, 9, 20, 49},    // 块比淡化区、比位移还短
            {40, 48, 3, 54}, {64, 33, 4, 41},              // 位移数不足 8 / 恰好 8 + 1
        };
        for (const SolaCase& c : cases) {
            for (const bool withTail : {true, false}) {
                checkSola(c, withTail, true, kind);
                checkSola(c, withTail, false, kind);
            }
        }
        for (const int block : {1, 239, 240, 960}) {
            checkFixedFade(block, 240, true, kind);
            checkFixedFade(block, 240, false, kind);
        }
        for (const int length : {1, 239, 240, 241, 479, 480, 481, 1920, 1999, 14400}) {
            checkEnvelope(length, 480, kind);
            checkEnvelope(length, 7, kind);
        }
    }
    checkRejections();
    std::printf("hotpath selftest OK: %d checks\n", checks);
    return 0;
}
