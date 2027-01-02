/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
// T-205 主机自测（只在单测里编译，不进 APK）：播放线程上的人声后级。
//
//   不带参数   逐项核对，由 AddressSanitizer / UBSan / LeakSanitizer 盯着；
//   race       控制线程和播放线程同时跑，由 ThreadSanitizer 盯着；
//   alloc      数一数预热之后还有没有分配或释放内存；
//   bench      打印一块 20 毫秒要算多久，供审查对照（不做快慢断言）。
#include "whale_rack_pro.hpp"

#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cmath>
#include <complex>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <limits>
#include <memory>
#include <new>
#include <thread>
#include <vector>

#ifdef COUNT_ALLOCATIONS
namespace {
std::atomic<long> allocations{0};
}
extern "C" {
void* __real_malloc(std::size_t size);
void* __real_calloc(std::size_t count, std::size_t size);
void* __real_realloc(void* old, std::size_t size);
void __real_free(void* old);
void* __wrap_malloc(std::size_t size) { ++allocations; return __real_malloc(size); }
void* __wrap_calloc(std::size_t count, std::size_t size) { ++allocations; return __real_calloc(count, size); }
void* __wrap_realloc(void* old, std::size_t size) { ++allocations; return __real_realloc(old, size); }
void __wrap_free(void* old) { ++allocations; __real_free(old); }
}
void* operator new(std::size_t size) {
    ++allocations;
    if (void* const memory = __real_malloc(size)) return memory;
    throw std::bad_alloc();
}
void operator delete(void* old) noexcept { ++allocations; __real_free(old); }
void operator delete(void* old, std::size_t) noexcept { ++allocations; __real_free(old); }
#endif

namespace {

using namespace whale_dsp::pro;
using Samples = std::vector<float>;
using Values = std::array<float, kValueCount>;

constexpr double kPi = 3.14159265358979323846;
constexpr double kRate = 48000.0;

int checks = 0;
int failures = 0;

/** 不对的接着往下查，一次把问题列全；同一处反复不对只留前面几十条。 */
bool failed() { return ++failures <= 40; }

void require(bool ok, const char* what) {
    ++checks;
    if (!ok && failed()) std::fprintf(stderr, "FAILED: %s\n", what);
}

void requireNear(double actual, double expected, double allowed, const char* what) {
    ++checks;
    if (!(std::fabs(actual - expected) <= allowed) && failed())
        std::fprintf(stderr, "FAILED: %s: %.6f, expected %.6f +- %.6f\n", what, actual, expected, allowed);
}

std::uint64_t randomState = 0x9E3779B97F4A7C15ULL;

/** [-1, 1) 均匀分布。 */
float uniform() {
    randomState ^= randomState << 13;
    randomState ^= randomState >> 7;
    randomState ^= randomState << 17;
    return static_cast<float>(static_cast<double>(randomState >> 40) / 8388608.0 - 1.0);
}

std::size_t pick(std::size_t count) { return static_cast<std::size_t>((uniform() + 1.0f) * 0.5f * static_cast<float>(count)) % count; }

double amplitude(double db) { return std::pow(10.0, db / 20.0); }
double inDb(double level) { return 20.0 * std::log10(level); }

// ---------------------------------------------------------------- 六套出厂数值与规格 §1.2 的核算结果

struct Preset {
    const char* name;
    float highpassHz;  // 0 = 关
    std::array<std::array<float, 3>, 5> bands;
    std::array<float, 3> deesser;     // Hz / 阈值 / 上限
    std::array<float, 5> compressor;  // 阈值 / 比 / 启动 / 释放 / 补偿
    float wetPercent;
    // 核算：400 / 3500 / 8000 Hz 相对 1 kHz，扫频最大提升与它的频率，-12 dBFS 时压多少
    std::array<double, 3> relative;
    double highest;
    double highestHz;
    double reduction;
};

constexpr std::array<Preset, 6> kPresets{{
    {"clear", 0.0f, {{{120.0f, 0.0f, 0.90f}, {400.0f, -2.5f, 0.90f}, {1000.0f, 0.0f, 0.90f}, {3000.0f, 1.5f, 0.90f}, {8000.0f, 2.5f, 0.90f}}},
     {6500.0f, -28.0f, 10.0f}, {-22.0f, 1.8f, 5.0f, 100.0f, 1.0f}, 0.0f, {-2.17, 2.20, 3.02}, 2.740, 7786.0, 4.44},
    {"near", 80.0f, {{{165.0f, -0.5f, 0.85f}, {320.0f, -1.7f, 1.00f}, {1150.0f, 0.5f, 0.90f}, {3300.0f, 1.2f, 0.90f}, {9200.0f, 1.6f, 0.80f}}},
     {7200.0f, -31.0f, 6.0f}, {-23.0f, 2.0f, 7.0f, 110.0f, 1.2f}, 2.0f, {-1.86, 1.12, 1.30}, 1.777, 8857.0, 5.50},
    {"radio", 65.0f, {{{140.0f, 1.8f, 1.00f}, {300.0f, -1.6f, 1.10f}, {900.0f, -0.4f, 0.95f}, {2600.0f, 1.4f, 1.00f}, {7200.0f, 0.6f, 0.85f}}},
     {5800.0f, -27.0f, 5.0f}, {-21.0f, 2.3f, 12.0f, 145.0f, 1.4f}, 0.0f, {-0.72, 1.40, 0.94}, 1.436, 2685.0, 5.09},
    {"game", 100.0f, {{{170.0f, -1.2f, 0.85f}, {420.0f, -2.0f, 1.00f}, {1200.0f, 0.6f, 0.95f}, {3000.0f, 2.2f, 1.00f}, {6000.0f, 1.0f, 0.95f}}},
     {6300.0f, -29.0f, 6.0f}, {-20.0f, 2.6f, 4.0f, 85.0f, 1.5f}, 0.0f, {-2.57, 2.11, 0.64}, 2.583, 3095.0, 4.92},
    {"live", 95.0f, {{{170.0f, -0.7f, 0.90f}, {350.0f, -1.6f, 1.10f}, {1050.0f, 0.3f, 1.00f}, {2750.0f, 1.5f, 0.95f}, {7800.0f, 1.0f, 0.90f}}},
     {6000.0f, -30.0f, 7.0f}, {-24.0f, 2.8f, 3.0f, 130.0f, 2.0f}, 0.0f, {-1.91, 1.13, 0.84}, 1.667, 2815.0, 7.71},
    {"hall", 70.0f, {{{145.0f, 0.3f, 0.85f}, {360.0f, -1.2f, 1.00f}, {1200.0f, 0.0f, 0.90f}, {3100.0f, 1.0f, 0.95f}, {9800.0f, 1.6f, 0.85f}}},
     {7400.0f, -27.0f, 5.0f}, {-18.0f, 1.6f, 18.0f, 190.0f, 0.6f}, 12.0f, {-1.05, 1.19, 1.52}, 1.691, 9645.0, 2.25},
}};

/** 机架页上没有的那几样，全都停在默认。 */
Values untouched() {
    Values v{};
    v[kCompressorKneeDb] = 6.0f;
    v[kAirHz] = 6000.0f;
    for (std::size_t band = 0; band < whale_dsp::kMaxProBands; ++band) {
        v[kProBands + 4 * band] = 1000.0f;
        v[kProBands + 4 * band + 2] = 1.0f;
    }
    return v;
}

Values valuesOf(const Preset& p) {
    Values v = untouched();
    v[kEnabled] = 1.0f;
    v[kHighpassOn] = p.highpassHz > 0.0f ? 1.0f : 0.0f;
    v[kHighpassHz] = p.highpassHz > 0.0f ? p.highpassHz : 80.0f;
    v[kEqualizerOn] = v[kDeesserOn] = v[kCompressorOn] = 1.0f;
    v[kSpaceOn] = p.wetPercent > 0.0f ? 1.0f : 0.0f;
    for (std::size_t band = 0; band < 5; ++band)
        for (std::size_t k = 0; k < 3; ++k) v[kBands + 3 * band + k] = p.bands[band][k];
    v[kDeesserHz] = p.deesser[0];
    v[kDeesserThresholdDb] = p.deesser[1];
    v[kDeesserMaxCutDb] = p.deesser[2];
    v[kCompressorThresholdDb] = p.compressor[0];
    v[kCompressorRatio] = p.compressor[1];
    v[kCompressorAttackMs] = p.compressor[2];
    v[kCompressorReleaseMs] = p.compressor[3];
    v[kCompressorMakeupDb] = p.compressor[4];
    v[kSpaceWet] = p.wetPercent / 100.0f;
    return v;
}

using ProBand = std::array<float, 4>;  // 频率、增益、Q、样子（0 峰、1 低搁架、2 高搁架）

Values with(Values v, const std::vector<ProBand>& bands) {
    v[kEqualizerOn] = 1.0f;
    v[kProCount] = static_cast<float>(bands.size());
    for (std::size_t band = 0; band < bands.size(); ++band)
        for (std::size_t k = 0; k < 4; ++k) v[kProBands + 4 * band + k] = bands[band][k];
    return v;
}

Values withAir(Values v, float hz, float drive, float mix) {
    v[kAirOn] = 1.0f;
    v[kAirHz] = hz;
    v[kAirDrive] = drive;
    v[kAirMix] = mix;
    return v;
}

/** 什么都不做、只是开着的一份。 */
Values plain() {
    Values v = valuesOf(kPresets[0]);
    v[kHighpassOn] = v[kEqualizerOn] = v[kDeesserOn] = v[kCompressorOn] = v[kSpaceOn] = 0.0f;
    v[kSpaceWet] = 0.12f;
    return v;
}

/** 十段均衡、空气感、软拐点全用上，别的照「近讲」。 */
Values professional() {
    Values v = valuesOf(kPresets[1]);
    v[kCompressorKneeDb] = 11.0f;
    return withAir(with(v, {{{90.0f, 2.5f, 0.7f, 1.0f}}, {{180.0f, -3.0f, 2.0f, 0.0f}}, {{320.0f, -2.0f, 1.4f, 0.0f}},
                            {{700.0f, 1.0f, 1.0f, 0.0f}}, {{1400.0f, -1.5f, 3.0f, 0.0f}}, {{2600.0f, 3.0f, 1.2f, 0.0f}},
                            {{4200.0f, -4.0f, 6.0f, 0.0f}}, {{6400.0f, 2.0f, 1.0f, 0.0f}}, {{9000.0f, 1.5f, 0.9f, 0.0f}},
                            {{12000.0f, 4.0f, 0.7f, 2.0f}}}),
                   5200.0f, 0.45f, 0.3f);
}

Program programOf(const Values& v, std::int32_t revision = 1, std::int64_t applyAt = -1) {
    Program p;
    require(design(v.data(), v.size(), &p), "legal settings are accepted");
    p.revision = revision;
    p.applyAt = applyAt;
    return p;
}

std::unique_ptr<RackPro> rackWith(const Values& v, std::size_t maxFrames = kMaxFrames) {
    auto rack = std::make_unique<RackPro>(maxFrames);
    rack->publish(programOf(v));
    return rack;
}

std::array<std::int32_t, kReadingCount> readingsOf(RackPro& rack) {
    std::array<std::int32_t, kReadingCount> r{};
    rack.status(r.data());
    return r;
}

void compare(RackPro& rack, Side side, bool match = false) {
    rack.compare(static_cast<std::uint32_t>(readingsOf(rack)[kEpoch]), side, match);
}

/** 按 block 切开跑完整段；流的位置从 position 起。 */
void play(RackPro& rack, Samples& audio, std::size_t block, std::int32_t generation = 1, std::int64_t position = 0) {
    for (std::size_t at = 0; at < audio.size(); at += block) {
        const std::size_t count = std::min(block, audio.size() - at);
        require(rack.process(audio.data() + at, count, generation, position + static_cast<std::int64_t>(at)) == whale_dsp::kStatusOk,
                "block accepted");
    }
}

Samples tone(std::size_t count, double hz, double level, double phase = 0.0) {
    Samples v(count);
    for (std::size_t i = 0; i < count; ++i)
        v[i] = static_cast<float>(level * std::sin(2.0 * kPi * hz * static_cast<double>(i) / kRate + phase));
    return v;
}

/** 忽大忽小的「元音 + 齿音」，各级门限都会反复跨过。 */
Samples speech(std::size_t count, float peak = 0.7f) {
    Samples v(count);
    const double phase = static_cast<double>(uniform()) * 3.0;
    for (std::size_t i = 0; i < count; ++i) {
        const double t = static_cast<double>(i);
        const double level = std::pow(10.0, -1.2 + 1.2 * std::sin(t * 0.0013 + phase));
        v[i] = peak * static_cast<float>(level * (0.55 * std::sin(t * 0.021) + 0.2 * std::sin(t * 0.0634) + 0.25 * static_cast<double>(uniform())));
    }
    return v;
}

double difference(const Samples& a, const Samples& b, std::size_t from = 0, std::size_t to = 0) {
    double worst = 0.0;
    for (std::size_t i = from; i < (to == 0 ? a.size() : to); ++i)
        worst = std::max(worst, std::fabs(static_cast<double>(a[i]) - static_cast<double>(b[i])));
    return worst;
}

// ---------------------------------------------------------------- 对照：逐样本、双精度、照规格的公式另写一遍

struct Section {
    double b0 = 1.0, b1 = 0.0, b2 = 0.0, a1 = 0.0, a2 = 0.0;
    double z1 = 0.0, z2 = 0.0;

    double step(double x) {
        const double y = b0 * x + z1;
        z1 = b1 * x - a1 * y + z2;
        z2 = b2 * x - a2 * y;
        return y;
    }

    double gainDb(double hz) const {
        const std::complex<double> z = std::polar(1.0, -2.0 * kPi * hz / kRate);
        return inDb(std::abs((b0 + b1 * z + b2 * z * z) / (1.0 + a1 * z + a2 * z * z)));
    }

    static Section highpass(double hz) {
        const double w = 2.0 * kPi * hz / kRate, alpha = std::sin(w) / (2.0 * 0.70710678118654752), a0 = 1.0 + alpha;
        Section s;
        s.b0 = s.b2 = (1.0 + std::cos(w)) / 2.0 / a0;
        s.b1 = -(1.0 + std::cos(w)) / a0;
        s.a1 = -2.0 * std::cos(w) / a0;
        s.a2 = (1.0 - alpha) / a0;
        return s;
    }

    static Section peaking(double hz, double db, double q) {
        const double w = 2.0 * kPi * hz / kRate, alpha = std::sin(w) / (2.0 * q), level = std::pow(10.0, db / 40.0);
        const double a0 = 1.0 + alpha / level;
        Section s;
        s.b0 = (1.0 + alpha * level) / a0;
        s.b1 = s.a1 = -2.0 * std::cos(w) / a0;
        s.b2 = (1.0 - alpha * level) / a0;
        s.a2 = (1.0 - alpha / level) / a0;
        return s;
    }

    static Section lowShelf(double hz, double db, double q) {
        const double A = std::pow(10.0, db / 40.0), w = 2.0 * kPi * hz / kRate, c = std::cos(w), r = std::sqrt(A) * std::sin(w) / q;
        const double a0 = (A + 1.0) + (A - 1.0) * c + r;
        Section s;
        s.b0 = A * ((A + 1.0) - (A - 1.0) * c + r) / a0;
        s.b1 = 2.0 * A * ((A - 1.0) - (A + 1.0) * c) / a0;
        s.b2 = A * ((A + 1.0) - (A - 1.0) * c - r) / a0;
        s.a1 = -2.0 * ((A - 1.0) + (A + 1.0) * c) / a0;
        s.a2 = ((A + 1.0) + (A - 1.0) * c - r) / a0;
        return s;
    }

    static Section highShelf(double hz, double db, double q) {
        const double A = std::pow(10.0, db / 40.0), w = 2.0 * kPi * hz / kRate, c = std::cos(w), r = std::sqrt(A) * std::sin(w) / q;
        const double a0 = (A + 1.0) - (A - 1.0) * c + r;
        Section s;
        s.b0 = A * ((A + 1.0) + (A - 1.0) * c + r) / a0;
        s.b1 = -2.0 * A * ((A - 1.0) + (A + 1.0) * c) / a0;
        s.b2 = A * ((A + 1.0) + (A - 1.0) * c - r) / a0;
        s.a1 = 2.0 * ((A - 1.0) - (A + 1.0) * c) / a0;
        s.a2 = ((A + 1.0) - (A - 1.0) * c - r) / a0;
        return s;
    }

    static Section firstOrder(double hz) {
        const double k = std::tan(kPi * hz / kRate);
        Section s;
        s.b0 = 1.0 / (1.0 + k);
        s.b1 = -s.b0;
        s.a1 = (k - 1.0) / (1.0 + k);
        return s;
    }
};

/** 半带滤波照定义写：96 kHz 上一个样本一个样本地走，不拆成两路。 */
class HalfBand {
public:
    double step(double x) {
        double even = x, odd = last_;
        last_ = x;
        for (std::size_t i = 0; i < 6; ++i) (i % 2 == 0 ? even : odd) = stages_[i].step(kCoefficients[i], i % 2 == 0 ? even : odd);
        return 0.5 * (even + odd);
    }

private:
    /** (c + z⁻²) / (1 + c z⁻²) */
    struct Stage {
        std::array<double, 2> in{}, out{};
        double step(double c, double x) {
            const double y = c * (x - out[1]) + in[1];
            in = {{x, in[0]}};
            out = {{y, out[0]}};
            return y;
        }
    };
    static constexpr std::array<double, 6> kCoefficients{{0.0682040760, 0.2402703580, 0.4486762359, 0.6411223671, 0.7999975637, 0.9344822355}};
    std::array<Stage, 6> stages_{};
    double last_ = 0.0;
};

/** 空气感照定义写：取高处 → 隔一个补零升到 96 kHz → 弯 → 滤 → 隔一个取一个 → 再取一次高处。 */
class Air {
public:
    Air(double hz, double drive, double mix) : split_(Section::highpass(hz)), clean_(split_), push_(30.0 * drive), mix_(mix) {}

    double added(double x) {
        const double band = split_.step(x);
        down_.step(bent(up_.step(2.0 * band)));
        return mix_ * (band + clean_.step(down_.step(bent(up_.step(0.0)))));
    }

private:
    double bent(double x) const {
        const double s = push_ * x / std::hypot(1.0, push_ * x);
        return 0.1 * s * s + 0.05 * s * s * s;
    }

    Section split_, clean_;
    HalfBand up_, down_;
    double push_, mix_;
};

class Model {
public:
    explicit Model(const Values& v) : v_(v), air_(at(kAirHz), at(kAirDrive), at(kAirMix)) {
        if (on(kHighpassOn)) chain_.push_back(Section::highpass(at(kHighpassHz)));
        double boost = 0.0;
        const auto pro = static_cast<std::size_t>(v[kProCount]);
        for (std::size_t band = 0; on(kEqualizerOn) && pro == 0 && band < 5; ++band) {
            const double db = static_cast<double>(v[kBands + 3 * band + 1]);
            chain_.push_back(Section::peaking(static_cast<double>(v[kBands + 3 * band]), db, static_cast<double>(v[kBands + 3 * band + 2])));
            boost += std::max(0.0, db);
        }
        if (on(kEqualizerOn) && pro > 0) {
            std::vector<Section> bands;
            for (std::size_t band = 0; band < pro; ++band) {
                const float* const b = v.data() + kProBands + 4 * band;
                const double hz = static_cast<double>(b[0]), db = static_cast<double>(b[1]), q = static_cast<double>(b[2]);
                bands.push_back(b[3] == 0.0f ? Section::peaking(hz, db, q) : b[3] == 1.0f ? Section::lowShelf(hz, db, q) : Section::highShelf(hz, db, q));
            }
            // 一个赫兹一个赫兹地找最高的地方。
            for (double hz = 20.0; hz <= 20000.0; hz += 1.0) {
                double total = 0.0;
                for (const Section& s : bands) total += s.gainDb(hz);
                boost = std::max(boost, total);
            }
            chain_.insert(chain_.end(), bands.begin(), bands.end());
        }
        if (on(kCompressorOn)) boost += std::max(0.0, at(kCompressorMakeupDb));
        trim_ = amplitude(-std::max(0.0, boost - 6.0));
        detect_ = Section::highpass(at(kDeesserHz));
        split_ = Section::firstOrder(at(kDeesserHz));
        constexpr std::array<float, 16> seconds{{0.0171f, 0.0183f, 0.0197f, 0.0211f, 0.0227f, 0.0241f, 0.0257f, 0.0271f,
                                                 0.0293f, 0.0307f, 0.0323f, 0.0337f, 0.0353f, 0.0367f, 0.0383f, 0.0397f}};
        for (const float s : seconds) lines_.emplace_back(static_cast<std::size_t>(48000.0f * s), 0.0);
    }

    double gainDb(double hz) const {
        double total = inDb(trim_);
        for (const Section& s : chain_) total += s.gainDb(hz);
        return total;
    }

    /** 高通、均衡之后。 */
    double front(double x) {
        x *= trim_;
        for (Section& s : chain_) x = s.step(x);
        return x;
    }

    double step(double x) {
        x = front(x);
        if (on(kDeesserOn)) {
            const double band = std::fabs(detect_.step(x)), high = split_.step(x);
            sibilance_ = band >= sibilance_ ? band : band + ease(60.0) * (sibilance_ - band);
            const double over = inDb(std::max(sibilance_, 1.0e-8)) - at(kDeesserThresholdDb);
            const double target = over > 0.0 ? amplitude(-std::min(at(kDeesserMaxCutDb), 0.75 * over)) : 1.0;
            soften_ = target + ease(target < soften_ ? 1.0 : 60.0) * (soften_ - target);
            x = (x - high) + high * soften_;
        }
        if (on(kCompressorOn)) {
            const double release = at(kCompressorReleaseMs), level = std::fabs(x);
            loudness_ = level >= loudness_ ? level : level + ease(release) * (loudness_ - level);
            const double over = inDb(std::max(loudness_, 1.0e-8)) - at(kCompressorThresholdDb), slope = 1.0 / at(kCompressorRatio) - 1.0;
            const double knee = at(kCompressorKneeDb), half = knee / 2.0;
            const double reduction = over >= half ? over * slope : over <= -half ? 0.0 : slope * (over + half) * (over + half) / (2.0 * knee);
            const double target = amplitude(at(kCompressorMakeupDb) + reduction);
            gain_ = target + ease(target < gain_ ? at(kCompressorAttackMs) : release) * (gain_ - target);
            x *= gain_;
        }
        if (on(kAirOn)) x += air_.added(x);
        if (on(kSpaceOn) && at(kSpaceWet) > 0.0) {
            std::array<double, 16> taps{}, mixed{};
            double returned = 0.0;
            for (std::size_t line = 0; line < 16; ++line) {
                taps[line] = lines_[line][clock_ % lines_[line].size()];
                returned += taps[line] / 4.0;
            }
            // 16 × 16 哈达玛矩阵：第 (行, 列) 的正负是「行 & 列」里 1 的个数的奇偶。
            for (std::size_t row = 0; row < 16; ++row)
                for (std::size_t column = 0; column < 16; ++column) {
                    const std::size_t both = row & column;
                    const bool odd = ((both ^ (both >> 1) ^ (both >> 2) ^ (both >> 3)) & 1) != 0;
                    mixed[row] += (odd ? -taps[column] : taps[column]) / 4.0;
                }
            for (std::size_t line = 0; line < 16; ++line) {
                damped_[line] = 0.2 * mixed[line] + 0.8 * damped_[line];
                lines_[line][clock_ % lines_[line].size()] = x / 4.0 + 0.72 * damped_[line] / (1.0 + std::fabs(damped_[line]));
            }
            ++clock_;
            x = x * (1.0 - at(kSpaceWet)) + returned * at(kSpaceWet);
        }
        return x;
    }

    static double guard(double x) {
        const double ceiling = std::pow(10.0, -1.0 / 20.0), magnitude = std::fabs(x);
        if (magnitude <= 0.8) return x;
        return std::copysign(0.8 + (ceiling - 0.8) * std::tanh((magnitude - 0.8) / (ceiling - 0.8)), x);
    }

private:
    bool on(Value which) const { return v_[which] != 0.0f; }
    double at(Value which) const { return static_cast<double>(v_[which]); }
    static double ease(double ms) { return std::exp(-1.0 / (kRate * ms / 1000.0)); }

    Values v_;
    std::vector<Section> chain_;
    double trim_ = 1.0;
    Section detect_, split_;
    Air air_;
    double sibilance_ = 0.0, soften_ = 1.0, loudness_ = 0.0, gain_ = 1.0;
    std::vector<std::vector<double>> lines_;
    std::array<double, 16> damped_{};
    std::size_t clock_ = 0;
};

// ---------------------------------------------------------------- R02：频响与动态

/** 后一半里这个频率的幅度。 */
double levelAt(const Samples& v, double hz) {
    double s = 0.0, c = 0.0;
    const std::size_t from = v.size() / 2;
    for (std::size_t i = from; i < v.size(); ++i) {
        const double w = 2.0 * kPi * hz * static_cast<double>(i) / kRate;
        s += static_cast<double>(v[i]) * std::sin(w);
        c += static_cast<double>(v[i]) * std::cos(w);
    }
    return 2.0 * std::hypot(s, c) / static_cast<double>(v.size() - from);
}

void checkPresetCurves() {
    for (const Preset& preset : kPresets) {
        Values v = valuesOf(preset);
        v[kDeesserOn] = v[kCompressorOn] = v[kSpaceOn] = 0.0f;
        const Model model(v);
        const double middle = model.gainDb(1000.0);
        const std::array<double, 3> spots{{400.0, 3500.0, 8000.0}};
        for (std::size_t i = 0; i < 3; ++i) requireNear(model.gainDb(spots[i]) - middle, preset.relative[i], 0.006, preset.name);
        double highest = -100.0, highestHz = 0.0;
        for (double hz = 20.0; hz <= 20000.0; hz += 1.0)
            if (const double db = model.gainDb(hz); db > highest) { highest = db; highestHz = hz; }
        requireNear(highest, preset.highest, 0.001, "highest boost");
        requireNear(highestHz, preset.highestHz, 1.0, "where the highest boost sits");

        std::vector<double> sweep{100.0, 200.0, 400.0, 1000.0, 2000.0, 3500.0, 5000.0, 8000.0, 12000.0, 16000.0, highestHz};
        for (const auto& band : preset.bands) sweep.push_back(static_cast<double>(band[0]));
        for (const double hz : sweep) {
            const auto rack = rackWith(v);
            Samples audio = tone(48000, hz, amplitude(-36.0));
            play(*rack, audio, 960);
            requireNear(inDb(levelAt(audio, hz)) + 36.0, model.gainDb(hz), 0.15, "measured response");
        }
    }
}

void checkDynamics() {
    for (const Preset& preset : kPresets) {
        Values v = valuesOf(preset);
        v[kHighpassOn] = v[kEqualizerOn] = v[kDeesserOn] = v[kSpaceOn] = 0.0f;
        {
            const auto rack = rackWith(v);
            Samples audio = tone(96000, 1000.0, amplitude(-12.0));
            play(*rack, audio, 960);
            const double change = inDb(levelAt(audio, 1000.0)) + 12.0 - static_cast<double>(preset.compressor[4]);
            requireNear(-change, preset.reduction, 0.25, "steady compression");
        }
        // 门限下 12 dB → 门限上 12 dB → 回去：启动、检测释放、增益释放逐个样本与对照一致。
        const auto stepped = [](double hz, double thresholdDb) {
            Samples audio = tone(72000, hz, amplitude(thresholdDb - 12.0));
            const Samples loud = tone(72000, hz, amplitude(thresholdDb + 12.0));
            std::copy(loud.begin() + 24000, loud.begin() + 48000, audio.begin() + 24000);
            return audio;
        };
        const auto follows = [](const Values& settings, Samples audio, const char* what) {
            Model model(settings);
            Samples expected(audio.size());
            for (std::size_t i = 0; i < audio.size(); ++i) expected[i] = static_cast<float>(Model::guard(model.step(static_cast<double>(audio[i]))));
            const auto rack = rackWith(settings);
            play(*rack, audio, 960);
            requireNear(difference(audio, expected), 0.0, 1.0e-4, what);
        };
        follows(v, stepped(1000.0, static_cast<double>(preset.compressor[0])), "compressor follows the reference");

        Values sibilant = plain();
        for (const Value which : {kDeesserOn, kDeesserHz, kDeesserThresholdDb, kDeesserMaxCutDb}) sibilant[which] = valuesOf(preset)[which];
        const Samples hiss = stepped(9000.0, static_cast<double>(preset.deesser[1]));
        follows(sibilant, hiss, "de-esser follows the reference");
        const auto rack = rackWith(sibilant);
        Samples audio = hiss;
        play(*rack, audio, 960);
        const double cut = static_cast<double>(readingsOf(*rack)[kSibilanceCentiDb]) / 100.0;
        require(cut > 1.0 && cut <= static_cast<double>(preset.deesser[2]) + 0.011, "the cut never exceeds its limit");

        follows(valuesOf(preset), speech(96000), "the whole chain follows the reference");
    }
}

/** 旧机架吃同一份数值（离线转换和试衣间还在用它），没碰到限幅时是同一个声音。 */
void checkLikeTheOldRack() {
    std::vector<Values> settings;
    for (const Preset& preset : kPresets) settings.push_back(valuesOf(preset));
    settings.push_back(professional());
    settings.push_back(withAir(valuesOf(kPresets[5]), 3000.0f, 1.0f, 0.5f));
    // 抬得太多要让出余量的，两边让的也得一样多。
    settings.push_back(with(valuesOf(kPresets[1]), {{{300.0f, 9.0f, 0.6f, 1.0f}}, {{350.0f, 7.0f, 1.0f, 0.0f}}, {{5000.0f, -6.0f, 0.7f, 2.0f}}}));
    for (const Values& v : settings) {
        whale_dsp::RackConfig config;
        config.highpassEnabled = v[kHighpassOn] != 0.0f;
        config.highpassHz = v[kHighpassHz];
        config.eqEnabled = config.deesserEnabled = config.compressorEnabled = true;
        for (std::size_t band = 0; band < 5; ++band) {
            config.eqFrequencyHz[band] = v[kBands + 3 * band];
            config.eqGainDb[band] = v[kBands + 3 * band + 1];
            config.eqQ[band] = v[kBands + 3 * band + 2];
        }
        config.proCount = static_cast<std::size_t>(v[kProCount]);
        for (std::size_t band = 0; band < config.proCount; ++band) {
            const float* const b = v.data() + kProBands + 4 * band;
            config.proBands[band] = {b[0], b[1], b[2], static_cast<whale_dsp::BandShape>(static_cast<std::uint8_t>(b[3]))};
        }
        config.deesserFrequencyHz = v[kDeesserHz];
        config.deesserThresholdDb = v[kDeesserThresholdDb];
        config.deesserMaxCutDb = v[kDeesserMaxCutDb];
        config.compressorThresholdDb = v[kCompressorThresholdDb];
        config.compressorRatio = v[kCompressorRatio];
        config.compressorAttackMs = v[kCompressorAttackMs];
        config.compressorReleaseMs = v[kCompressorReleaseMs];
        config.compressorMakeupDb = v[kCompressorMakeupDb];
        config.compressorKneeDb = v[kCompressorKneeDb];
        config.airEnabled = v[kAirOn] != 0.0f;
        config.airFrequencyHz = v[kAirHz];
        config.airDrive = v[kAirDrive];
        config.airMix = v[kAirMix];
        config.reverbEnabled = v[kSpaceOn] != 0.0f;
        config.reverbWet = v[kSpaceWet];
        const auto old = std::make_unique<whale_dsp::RackEngine>(48000u, 1u, std::size_t{960}, config);
        const auto rack = rackWith(v);
        Samples expected = speech(48000, 0.4f);
        Samples audio = expected;
        for (std::size_t at = 0; at < expected.size(); at += 960) old->process(expected.data() + at, expected.data() + at, 960);
        play(*rack, audio, 960);
        requireNear(difference(audio, expected), 0.0, 2.0e-3, "same sound as the offline rack");
    }
}

void checkHeadroom() {
    Values v = plain();
    v[kEqualizerOn] = 1.0f;
    for (std::size_t band = 0; band < 5; ++band) v[kBands + 3 * band + 1] = 3.0f;  // 合计 15 dB，让掉 9 dB
    const auto rack = rackWith(v);
    Samples audio = tone(48000, 1000.0, amplitude(-36.0));
    play(*rack, audio, 960);
    requireNear(inDb(levelAt(audio, 1000.0)) + 36.0, Model(v).gainDb(1000.0), 0.02, "headroom is taken before the filters");
    Values quiet = v;
    for (std::size_t band = 0; band < 5; ++band) quiet[kBands + 3 * band + 1] = 1.2f;  // 正好 6 dB：不让
    require(std::fabs(programOf(quiet).sections[0].b0 - 1.0f) < 1.0e-6f, "six decibels need no headroom");
}

// ---------------------------------------------------------------- T-236：十段均衡、拐点、空气感

/** 照参考模型逐样本走一遍，和出货的比。 */
void requireFollows(const Values& settings, Samples audio, const char* what) {
    Model model(settings);
    Samples expected(audio.size());
    for (std::size_t i = 0; i < audio.size(); ++i) expected[i] = static_cast<float>(Model::guard(model.step(static_cast<double>(audio[i]))));
    const auto rack = rackWith(settings);
    play(*rack, audio, 960);
    requireNear(difference(audio, expected), 0.0, 1.0e-4, what);
}

void checkProfessionalEqualizer() {
    const auto measured = [](const Values& v, double hz) {
        const auto rack = rackWith(v);
        Samples audio = tone(48000, hz, amplitude(-36.0));
        play(*rack, audio, 960);
        return inDb(levelAt(audio, hz)) + 36.0;
    };
    // 搁架该有的样子，不看公式：一头抬满，拐点上一半，另一头不动。
    const Values low = with(plain(), {{{200.0f, 6.0f, 0.7071f, 1.0f}}}), high = with(plain(), {{{5000.0f, -8.0f, 0.7071f, 2.0f}}});
    requireNear(measured(low, 30.0), 6.0, 0.05, "low shelf lifts everything below");
    requireNear(measured(low, 200.0), 3.0, 0.05, "half way at the corner");
    requireNear(measured(low, 3000.0), 0.0, 0.02, "and leaves the top alone");
    requireNear(measured(high, 18000.0), -8.0, 0.1, "high shelf drops everything above");
    requireNear(measured(high, 5000.0), -4.0, 0.05, "half way at the corner");
    requireNear(measured(high, 300.0), 0.0, 0.02, "and leaves the bottom alone");

    // 十段各自在自己的频率上都管用，两头到 40 和 16000 Hz。
    std::vector<ProBand> ten;
    for (std::size_t band = 0; band < 10; ++band)
        ten.push_back({{40.0f * std::pow(400.0f, static_cast<float>(band) / 9.0f), band % 2 == 0 ? 5.0f : -7.0f, 4.0f, 0.0f}});
    for (std::size_t count = 1; count <= 10; ++count) {
        const Values v = with(plain(), {ten.begin(), ten.begin() + static_cast<std::ptrdiff_t>(count)});
        require(programOf(v).wide == (count > 5), "the last five sections only run when they are used");
        const Model model(v);
        for (const ProBand& band : ten)
            requireNear(measured(v, static_cast<double>(band[0])), model.gainDb(static_cast<double>(band[0])), 0.1, "ten band response");
    }
    requireFollows(professional(), speech(96000), "the professional chain follows the reference");
    // 均衡关着，十段写着也不响。
    Values off = with(plain(), ten);
    off[kEqualizerOn] = 0.0f;
    requireNear(measured(off, 40.0), 0.0, 1.0e-4, "switched off means off");
}

void checkTrueHeadroom() {
    const auto trim = [](const std::vector<ProBand>& bands, float makeup = 0.0f) {
        Values v = with(plain(), bands);
        v[kCompressorOn] = makeup > 0.0f ? 1.0f : 0.0f;
        v[kCompressorMakeupDb] = makeup;
        return inDb(static_cast<double>(programOf(v).sections[0].b0));
    };
    requireNear(trim({{{1000.0f, 12.0f, 1.0f, 0.0f}}, {{1000.0f, -12.0f, 1.0f, 0.0f}}}), 0.0, 1.0e-4, "a boost that is cut away again needs no room");
    requireNear(trim({{{1000.0f, 8.0f, 1.0f, 0.0f}}, {{1000.0f, 8.0f, 1.0f, 0.0f}}}), -10.0, 0.01, "two on the same spot add up");
    requireNear(trim({{{100.0f, 8.0f, 2.0f, 0.0f}}, {{10000.0f, 8.0f, 2.0f, 0.0f}}}), -2.0, 0.02, "two far apart do not");
    requireNear(trim({{{1234.5f, 12.0f, 10.0f, 0.0f}}}), -6.0, 0.01, "a narrow peak between two grid points is not missed");
    requireNear(trim({{{1000.0f, 5.0f, 1.0f, 0.0f}}}, 4.0f), -3.0, 0.01, "make-up gain counts too");
    // Q 大的搁架，最响的地方不在它标的频率上：16 kHz 那一段最高 29.54 dB，在 18.09 kHz。
    const ProBand steep{{16000.0f, 12.0f, 10.0f, 2.0f}};
    for (const std::size_t count : {1u, 2u, 10u})
        requireNear(trim(std::vector<ProBand>(count, steep)), 6.0 - 29.5369 * static_cast<double>(count), 0.01, "a shelf rings beside its own frequency");
}

void checkKnee() {
    Values v = plain();
    v[kCompressorOn] = 1.0f;
    v[kCompressorThresholdDb] = -20.0f;
    v[kCompressorRatio] = 4.0f;
    v[kCompressorMakeupDb] = 0.0f;
    // 正好在门限上：硬拐点一点不压，越软压得越早。
    const std::array<std::array<double, 2>, 4> expected{{{{0.0, 0.0}}, {{3.0, -0.28125}}, {{6.0, -0.5625}}, {{12.0, -1.125}}}};
    for (const auto& [knee, change] : expected) {
        v[kCompressorKneeDb] = static_cast<float>(knee);
        const auto rack = rackWith(v);
        Samples audio(96000, static_cast<float>(amplitude(-20.0) * (1.0 - 1.0e-6)));
        play(*rack, audio, 960);
        requireNear(inDb(static_cast<double>(audio.back())) + 20.0, change, 0.005, "how early the knee starts");
        requireFollows(v, speech(48000), "every knee follows the reference");
    }
}

void checkAir() {
    const std::array<Values, 4> settings{{withAir(plain(), 6000.0f, 0.3f, 0.2f), withAir(plain(), 2000.0f, 1.0f, 0.5f),
                                          withAir(plain(), 10000.0f, 0.6f, 0.35f), withAir(plain(), 3000.0f, 0.0f, 0.5f)}};
    for (const Values& v : settings) {
        requireFollows(v, speech(48000, 0.5f), "the exciter follows the reference");
        const auto rack = rackWith(v);
        Samples silence(9600, 0.0f);
        play(*rack, silence, 960);
        require(std::all_of(silence.begin(), silence.end(), [](float x) { return x == 0.0f; }), "nothing in, nothing out");
        // 再响也有上限，也不出坏数；安静下来以后自己也静下来。
        Samples loud(48000);
        for (std::size_t i = 0; i < loud.size(); ++i) loud[i] = i < 24000 ? 4.0f * uniform() : 0.0f;
        play(*rack, loud, 960);
        for (const float x : loud) require(std::isfinite(x) && std::fabs(x) <= kCeiling, "bounded whatever comes in");
        for (std::size_t i = 36000; i < loud.size(); ++i) require(std::fabs(loud[i]) < 1.0e-9f, "no ringing left behind");
    }
    for (const float x : {0.0f, 1.0e-30f, 0.01f, 1.0f, 1.0e6f, 1.0e30f})
        for (const float push : {0.0f, 1.0f, 30.0f})
            for (const float y : {whale_dsp::detail::bend(x, push), whale_dsp::detail::bend(-x, push)})
                require(std::isfinite(y) && y >= 0.0f && y <= 0.1501f, "the curve itself is bounded");

    // 力度是 0：只是把高处抬一点，不长谐波。
    const auto added = [](double hz, float drive, double at) {
        const auto rack = rackWith(withAir(plain(), 6000.0f, drive, 0.5f));
        Samples audio = tone(48000, hz, 0.1);
        play(*rack, audio, 960);
        return inDb(levelAt(audio, at));
    };
    require(added(7000.0, 0.0f, 14000.0) < -120.0, "no drive, no harmonics");
    const double gentle = added(7000.0, 0.3f, 14000.0), hard = added(7000.0, 1.0f, 14000.0);
    requireNear(gentle, -41.3, 0.5, "the second harmonic at a third of the drive");
    require(hard > gentle + 4.0, "more drive, more harmonics");
    // 人声的底子不动：1 kHz 差不到 0.15 dB，也不在低处冒出新东西。
    requireNear(added(1000.0, 1.0f, 1000.0) + 20.0, 0.0, 0.15, "the body of the voice stays");
    require(added(7000.0, 1.0f, 2000.0) < -75.0, "and nothing folds back under it");

    // 关着、比例是 0：一个比特都不差；原声一个样本都不晚。
    const Samples source = speech(9600, 0.5f);
    for (const Values& v : {withAir(plain(), 6000.0f, 1.0f, 0.0f), plain()}) {
        Samples audio = source;
        play(*rackWith(v), audio, 960);
        require(audio == source, "switched off is the voice itself");
    }
    Samples click(960, 0.0f);
    click[100] = 0.5f;
    play(*rackWith(settings[0]), click, 960);
    require(click[99] == 0.0f && std::fabs(click[100] - 0.5f) < 0.1f, "the voice itself is not delayed");

    // 换参数：新旧两套听同一路声音，按半个余弦换过去；同一份再发一次什么都不发生。
    const std::size_t turn = 4800 + 77;
    const Values from = settings[0], to = settings[1];
    const auto rack = rackWith(from);
    Samples audio = source;
    rack->process(audio.data(), turn, 1, 0);
    rack->publish(programOf(to, 2));
    rack->process(audio.data() + turn, 1000, 1, 0);
    rack->publish(programOf(to, 3));
    rack->process(audio.data() + turn + 1000, audio.size() - turn - 1000, 1, 0);
    Air old(6000.0, static_cast<double>(0.3f), static_cast<double>(0.2f)), fresh(2000.0, 1.0, 0.5);
    double worst = 0.0;
    for (std::size_t i = 0; i < source.size(); ++i) {
        const double x = static_cast<double>(source[i]), before = old.added(x), after = i >= turn ? fresh.added(x) : 0.0;
        const double w = i < turn ? 0.0 : i - turn >= 480 ? 1.0 : 0.5 * (1.0 - std::cos(kPi * static_cast<double>(i - turn) / 479.0));
        worst = std::max(worst, std::fabs(static_cast<double>(audio[i]) - Model::guard(x + before * (1.0 - w) + after * w)));
    }
    requireNear(worst, 0.0, 1.0e-4, "ten millisecond fade between two exciters");
}

// ---------------------------------------------------------------- R03：连续与保护

/** 一段带操作的流：每一节开头换参数或切对比，节内怎么切块都得是同一个声音。 */
Samples scripted(const Samples& source, std::size_t block) {
    const auto rack = std::make_unique<RackPro>(kMaxFrames);
    rack->publish(programOf(valuesOf(kPresets[0])));
    Samples audio = source;
    const std::array<std::size_t, 10> lengths{{24000, 100, 24000, 130, 24000, 77, 24000, 24000, 24000, 24000}};
    std::size_t at = 0;
    std::uint64_t dice = 99;
    for (std::size_t part = 0; part < lengths.size(); ++part) {
        switch (part) {
            case 1: rack->publish(programOf(valuesOf(kPresets[5]), 2)); break;
            case 2: rack->publish(programOf(professional(), 3)); break;  // 上一次还没淡完
            case 3: compare(*rack, kDry); break;
            case 4: compare(*rack, kPolished); break;  // 切到一半反悔
            case 5: rack->publish(programOf(plain(), 4)); break;
            case 6: rack->publish(programOf(valuesOf(kPresets[5]), 5, static_cast<std::int64_t>(at) + 12345)); break;
            case 7: compare(*rack, kCommitted, true); break;
            case 8: {
                Values off = valuesOf(kPresets[4]);
                off[kEnabled] = 0.0f;
                rack->publish(programOf(off, 6));
                compare(*rack, kCommitted);
                break;
            }
            case 9: rack->publish(programOf(valuesOf(kPresets[4]), 7)); break;
            default: break;
        }
        for (const std::size_t end = at + lengths[part]; at < end;) {
            dice = dice * 6364136223846793005ULL + 1442695040888963407ULL;
            const std::size_t want = block == 0 ? 1 + static_cast<std::size_t>((dice >> 33) % 3000) : block;
            const std::size_t count = std::min(want, end - at);
            require(rack->process(audio.data() + at, count, 1, static_cast<std::int64_t>(at)) == whale_dsp::kStatusOk, "block accepted");
            at += count;
        }
    }
    require(at == audio.size(), "the script covers the stream");
    require(readingsOf(*rack)[kRevision] == 7, "the last settings are the ones in use");
    return audio;
}

void checkBlockSizes() {
    const Samples source = speech(6 * 24000 + 24000 + 100 + 130 + 77);
    const Samples whole = scripted(source, 960);
    for (const float x : whole) require(std::isfinite(x) && std::fabs(x) <= kCeiling, "finite and below -1 dBFS");
    for (const std::size_t block : {std::size_t{1}, std::size_t{959}, std::size_t{4096}, std::size_t{24000}, std::size_t{0}})
        requireNear(difference(scripted(source, block), whole), 0.0, 1.0e-4, "the same sound however it is cut");
}

void checkFades() {
    const std::size_t turn = 9600 + 333;
    const Samples source = speech(24000, 0.4f);
    Values from = valuesOf(kPresets[1]), to = valuesOf(kPresets[3]), wide = professional();
    for (Values* v : {&from, &to, &wide}) (*v)[kDeesserOn] = (*v)[kCompressorOn] = (*v)[kSpaceOn] = (*v)[kAirOn] = 0.0f;
    const auto curve = [](std::size_t n, std::size_t length) {
        return n >= length ? 1.0 : 0.5 * (1.0 - std::cos(kPi * static_cast<double>(n) / static_cast<double>(length - 1)));
    };
    using Change = std::array<const Values*, 2>;
    for (const Change& change : {Change{{&from, &to}}, Change{{&from, &wide}}, Change{{&wide, &to}}}) {
        // 换参数：旧的一直往前走，新的从 480 个样本以前的安静开始预热，按半个余弦换过去。
        const auto rack = rackWith(*change[0]);
        Samples audio = source;
        rack->process(audio.data(), turn, 1, 0);
        rack->publish(programOf(*change[1], 2));
        rack->process(audio.data() + turn, audio.size() - turn, 1, static_cast<std::int64_t>(turn));
        Model old(*change[0]), fresh(*change[1]);
        double worst = 0.0;
        for (std::size_t i = 0; i < source.size(); ++i) {
            const double x = static_cast<double>(source[i]);
            const double before = old.front(x);
            const double after = i + 480 >= turn ? fresh.front(x) : 0.0;
            const double w = i < turn ? 0.0 : curve(i - turn, 480);
            worst = std::max(worst, std::fabs(static_cast<double>(audio[i]) - Model::guard(before * (1.0 - w) + after * w)));
        }
        requireNear(worst, 0.0, 1.0e-4, "ten millisecond fade between two filters");
    }
    {
        // 对比：5 毫秒走到干声；走到一半反悔，从走到的地方接着走回来。
        const auto rack = rackWith(from);
        Samples audio = source;
        rack->process(audio.data(), turn, 1, 0);
        compare(*rack, kDry);
        rack->process(audio.data() + turn, 100, 1, 0);
        compare(*rack, kPolished);
        rack->process(audio.data() + turn + 100, 4000, 1, 0);
        compare(*rack, kDry);
        rack->process(audio.data() + turn + 4100, audio.size() - turn - 4100, 1, 0);
        Model polished(from);
        const double reached = 1.0 - curve(99, 240);
        double worst = 0.0;
        for (std::size_t i = 0; i < source.size(); ++i) {
            const double dry = static_cast<double>(source[i]), wet = polished.front(dry);
            const double w = i < turn ? 1.0
                : i < turn + 100      ? 1.0 - curve(i - turn, 240)
                : i < turn + 4100     ? reached + (1.0 - reached) * curve(i - turn - 100, 240)
                                      : 1.0 - curve(i - turn - 4100, 240);
            worst = std::max(worst, std::fabs(static_cast<double>(audio[i]) - Model::guard(dry * (1.0 - w) + wet * w)));
        }
        requireNear(worst, 0.0, 1.0e-4, "five millisecond comparison");
        for (std::size_t i = turn + 4100 + 240; i < source.size(); ++i) require(audio[i] == source[i], "the dry side is the voice itself");
    }
    {
        // 同一份参数再发一次，什么都不该发生。
        const auto still = rackWith(valuesOf(kPresets[5])), again = rackWith(valuesOf(kPresets[5]));
        Samples a = source, b = source;
        play(*still, a, 960);
        again->process(b.data(), turn, 1, 0);
        again->publish(programOf(valuesOf(kPresets[5]), 2));
        again->process(b.data() + turn, b.size() - turn, 1, 0);
        requireNear(difference(a, b), 0.0, 2.0e-6, "publishing the same settings changes nothing");
    }
}

void checkThousandSwitches() {
    const auto rack = rackWith(valuesOf(kPresets[0]));
    Samples audio = tone(960 * 1200, 220.0, 0.3);
    for (std::size_t turn = 0; turn < 1200; ++turn) {
        if (turn > 0 && turn <= 1000) {
            if (turn % 4 == 0) {
                compare(*rack, static_cast<Side>(pick(3)), pick(2) == 0);
            } else {
                Values v = valuesOf(kPresets[pick(6)]);
                v[kEnabled] = pick(5) == 0 ? 0.0f : 1.0f;
                for (std::size_t band = 0; band < 5; ++band) {
                    v[kBands + 3 * band] *= 1.0f + 0.3f * uniform();
                    v[kBands + 3 * band + 1] = 6.0f * uniform();
                    v[kBands + 3 * band + 2] = 1.7f + 1.3f * uniform();
                }
                for (const Value flag : {kHighpassOn, kEqualizerOn, kDeesserOn, kCompressorOn, kSpaceOn, kAirOn}) v[flag] = pick(3) == 0 ? 0.0f : 1.0f;
                v[kProCount] = pick(2) == 0 ? 0.0f : static_cast<float>(1 + pick(10));
                for (std::size_t band = 0; band < 10; ++band) {
                    float* const b = v.data() + kProBands + 4 * band;
                    b[0] = 200.0f * std::pow(60.0f, 0.5f + 0.5f * uniform());
                    b[1] = 6.0f * uniform();
                    b[2] = 1.7f + 1.3f * uniform();
                    b[3] = static_cast<float>(pick(3));
                }
                v[kCompressorKneeDb] = 6.0f + 6.0f * uniform();
                v[kAirHz] = 6000.0f + 4000.0f * uniform();
                v[kAirDrive] = 0.5f + 0.5f * uniform();
                v[kAirMix] = 0.25f + 0.25f * uniform();
                rack->publish(programOf(v, static_cast<std::int32_t>(turn)));
            }
        }
        require(rack->process(audio.data() + turn * 960, 960, 1, 0) == whale_dsp::kStatusOk, "block accepted");
    }
    float step = 0.0f;
    for (std::size_t i = 0; i < audio.size(); ++i) {
        require(std::isfinite(audio[i]) && std::fabs(audio[i]) <= kCeiling, "finite and limited through a thousand switches");
        if (i > 0) step = std::max(step, std::fabs(audio[i] - audio[i - 1]));
    }
    // 220 Hz、最响 0.8 时，相邻两个样本本来就差 0.023；硬切一下是零点几。
    require(step < 0.035f, "no click in a thousand switches");
}

void checkProtection() {
    requireNear(static_cast<double>(kCeiling), std::pow(10.0, -1.0 / 20.0), 1.0e-7, "ceiling is -1 dBFS");
    float last = -1.0f;
    for (int i = 0; i <= 40000; ++i) {
        const float x = static_cast<float>(i) * 1.0e-4f, y = protect(x);
        require(y >= last - 1.0e-7f && y <= kCeiling && protect(-x) == -y, "monotonic, symmetric, never above the ceiling");
        require(x > kProtectKnee || y == x, "untouched below the knee");
        requireNear(static_cast<double>(y), Model::guard(static_cast<double>(x)), 1.0e-6, "protection curve");
        last = y;
    }
    // 机架关着：0.80 以下一个比特都不改，超过的照样收住；坏数变成零。
    Values off = valuesOf(kPresets[4]);
    off[kEnabled] = 0.0f;
    const auto rack = rackWith(off);
    Samples audio(4096);
    for (float& x : audio) x = 1.5f * uniform();
    audio[7] = std::numeric_limits<float>::quiet_NaN();
    audio[8] = std::numeric_limits<float>::infinity();
    audio[9] = -std::numeric_limits<float>::infinity();
    const Samples input = audio;
    play(*rack, audio, 960);
    for (std::size_t i = 0; i < audio.size(); ++i)
        require(audio[i] == (std::isfinite(input[i]) ? protect(input[i]) : 0.0f), "switched off it only protects");
    require(readingsOf(*rack)[kBadSamples] == 3, "broken samples are counted");

    for (const Preset& preset : kPresets) {
        const auto loud = rackWith(valuesOf(preset));
        Samples hard(48000);
        for (std::size_t i = 0; i < hard.size(); ++i) {
            const std::size_t part = i / 8000;
            hard[i] = part == 0 ? 1.0f : part == 1 ? (i % 2 == 0 ? 1.0f : -1.0f) : part == 2 ? (i % 8000 == 0 ? 4.0f : 0.0f)
                : part == 3 ? 0.0f : part == 4 ? 4.0f * uniform() : (i % 97 == 13 ? std::numeric_limits<float>::quiet_NaN() : 0.4f * uniform());
        }
        play(*loud, hard, 960);
        for (const float x : hard) require(std::isfinite(x) && std::fabs(x) <= kCeiling, "steps, impulses and broken samples stay limited");
        const auto readings = readingsOf(*loud);
        require(readings[kPeakOutMillionths] <= 891252 && readings[kProtectedSamples] > 0, "the readings say so too");
        require(readingsOf(*loud)[kPeakOutMillionths] == 0, "peaks start over once they are read");
    }
}

void checkRefusals() {
    for (const std::size_t limit : {std::size_t{1}, std::size_t{959}, std::size_t{960}, std::size_t{4096}, std::size_t{24000}}) {
        const auto rack = rackWith(valuesOf(kPresets[5]), limit);
        Samples audio(limit + 1, 0.5f);
        require(rack->process(audio.data(), limit + 1, 1, 0) == whale_dsp::kStatusFrameLimit, "one more than the limit is refused");
        require(rack->process(audio.data(), 0, 1, 0) == whale_dsp::kStatusInvalidArgument, "empty block refused");
        require(rack->process(nullptr, 1, 1, 0) == whale_dsp::kStatusInvalidArgument, "null refused");
        for (const float x : audio) require(x == 0.5f, "a refused call writes nothing");
        require(rack->process(audio.data(), limit, 1, 0) == whale_dsp::kStatusOk, "the limit itself is fine");
        require(audio[limit] == 0.5f, "nothing written past the block");
    }
    Program kept = programOf(valuesOf(kPresets[2]), 9);
    const Values good = valuesOf(kPresets[2]);
    const auto refused = [&](Value which, float value) {
        Values bad = good;
        bad[which] = value;
        require(!design(bad.data(), bad.size(), &kept) && kept.revision == 9, "one bad number refuses the whole set");
    };
    for (std::size_t i = 0; i < kValueCount; ++i) {
        refused(static_cast<Value>(i), std::numeric_limits<float>::quiet_NaN());
        refused(static_cast<Value>(i), std::numeric_limits<float>::infinity());
        refused(static_cast<Value>(i), -1000.0f);
    }
    refused(kEnabled, 0.5f);
    refused(kBands, 22000.0f);
    refused(kCompressorRatio, 0.9f);
    refused(kSpaceWet, 0.6f);
    refused(kCompressorKneeDb, 24.5f);
    refused(kAirOn, 0.5f);
    refused(kAirHz, 16001.0f);
    refused(kAirDrive, 1.01f);
    refused(kAirMix, 0.51f);
    refused(kProCount, 2.5f);
    refused(kProCount, 11.0f);
    refused(kProBands, 21601.0f);
    refused(static_cast<Value>(kProBands + 3), 3.0f);
    refused(static_cast<Value>(kProBands + 7), 0.5f);
    require(!design(good.data(), good.size() - 1, &kept) && !design(nullptr, kValueCount, &kept), "wrong length refused");
}

// ---------------------------------------------------------------- 暂停、换引擎、换音色

bool allZero(const Samples& v, std::size_t from = 0) {
    return std::all_of(v.begin() + static_cast<std::ptrdiff_t>(from), v.end(), [](float x) { return x == 0.0f; });
}

void checkNothingSurvivesAPause() {
    Values hall = valuesOf(kPresets[5]);
    hall[kSpaceWet] = 0.5f;
    for (const int way : {0, 1, 2}) {
        const auto rack = rackWith(hall);
        Samples voice = speech(48000);
        play(*rack, voice, 960);
        compare(*rack, kPolished, true);
        voice = speech(960);
        play(*rack, voice, 960);
        const auto epoch = readingsOf(*rack)[kEpoch];
        if (way == 1) rack->hush();
        Samples after(24000, 0.0f);
        play(*rack, after, 960, way == 2 ? 2 : 1);
        if (way == 0) {
            require(!allZero(after), "a pause between two words lets the room ring out");
            require(readingsOf(*rack)[kEpoch] == epoch, "and the comparison goes on");
        } else {
            require(allZero(after), "stopping or changing the engine leaves nothing behind");
            const auto readings = readingsOf(*rack);
            require(readings[kEpoch] != epoch && readings[kMatch] == kMatchOff && readings[kMixPermille] == 1000,
                    "and the comparison is over");
        }
    }
    // 暂停期间换了参数：下一句直接就是新的，不从旧的淡过去。
    const auto rack = rackWith(valuesOf(kPresets[5])), straight = rackWith(valuesOf(kPresets[1]));
    Samples voice = speech(9600);
    play(*rack, voice, 960);
    rack->hush();
    rack->publish(programOf(valuesOf(kPresets[1]), 2));
    Samples a = speech(9600), b = a;
    play(*rack, a, 960, 2);
    play(*straight, b, 960, 2);
    require(a == b, "after a pause the new settings start clean");
}

void checkNewVoiceStartsAtItsFirstSample() {
    Values hall = plain();
    hall[kSpaceOn] = 1.0f;
    hall[kSpaceWet] = 0.5f;
    const std::size_t border = 960 * 10 + 437;
    const std::int64_t origin = 5'000'000'000LL;
    // 前面有声音、到分界处停下；空间一直开着，看旧的尾巴收没收掉。
    Samples source = speech(960 * 30);
    std::fill(source.begin() + static_cast<std::ptrdiff_t>(border), source.end(), 0.0f);
    const auto untouched = rackWith(hall), switched = rackWith(hall), late = rackWith(hall);
    Samples before = source, after = source, behind = source;
    play(*untouched, before, 960, 1, origin);
    switched->process(after.data(), 960, 1, origin);
    switched->publish(programOf(hall, 2, origin + static_cast<std::int64_t>(border)));
    for (std::size_t at = 960; at < after.size(); at += 960) {
        switched->process(after.data() + at, 960, 1, origin + static_cast<std::int64_t>(at));
        require(readingsOf(*switched)[kRevision] == (at + 960 > border ? 2 : 1), "in use exactly from its first block");
    }
    require(std::memcmp(before.data(), after.data(), border * sizeof(float)) == 0, "nothing changes before the border");
    require(!allZero(before, border + 240) && allZero(after, border + 240), "the old voice's room is gone five milliseconds in");
    // 消息来晚了：马上用上。
    late->process(behind.data(), 960 * 12, 1, origin);
    late->publish(programOf(hall, 2, origin + static_cast<std::int64_t>(border)));
    late->process(behind.data() + 960 * 12, 960, 1, origin + 960 * 12);
    require(readingsOf(*late)[kRevision] == 2, "a late message applies at once");
}

// ---------------------------------------------------------------- 盲听配平、跟不上

double loudness(const Samples& v, std::size_t from) {
    double power = 0.0;
    for (std::size_t i = from; i < v.size(); ++i) power += static_cast<double>(v[i]) * static_cast<double>(v[i]);
    return 10.0 * std::log10(power / static_cast<double>(v.size() - from));
}

void checkBlindLevels() {
    struct Case { float makeup; double louder; MatchState result; };
    for (const Case& c : {Case{4.0f, 4.0, kMatchDone}, Case{-4.0f, -4.0, kMatchDone}, Case{-6.8f, -6.8, kMatchDone}, Case{-9.0f, -9.0, kMatchUneven}}) {
        Values v = plain();
        v[kCompressorOn] = 1.0f;
        v[kCompressorRatio] = 1.0f;
        v[kCompressorMakeupDb] = c.makeup;
        const auto rack = rackWith(v);
        // 补偿是按释放时间慢慢加上来的：先放够一秒，再量响多少。
        Samples warm = tone(48000, 300.0, 0.2);
        play(*rack, warm, 960);
        compare(*rack, kDry, true);
        Samples dry = tone(48000, 300.0, 0.2);
        play(*rack, dry, 960);
        const auto readings = readingsOf(*rack);
        require(readings[kMatch] == c.result, "says whether it worked");
        requireNear(static_cast<double>(readings[kLouderCentiDb]) / 100.0, c.louder, 0.05, "how much louder the polished side is");
        require((readings[kDryCutCentiDb] == 0) == (c.louder > 0.0) && (readings[kPolishedCutCentiDb] == 0) == (c.louder < 0.0),
                "only the louder side is turned down");
        require(std::max(readings[kDryCutCentiDb], readings[kPolishedCutCentiDb]) <= 600, "by six decibels at most");
        compare(*rack, kPolished, true);
        Samples wet = tone(48000, 300.0, 0.2);
        play(*rack, wet, 960);
        const double gap = std::fabs(loudness(wet, 24000) - loudness(dry, 24000));
        require(c.result == kMatchDone ? gap <= 1.0 : gap > 1.0, "both sides equally loud, or honestly not");
        const double untouched = inDb(0.2 / std::sqrt(2.0));
        require(loudness(dry, 24000) <= untouched + 0.01, "never turned up");
        compare(*rack, kDry, false);
        Samples back = tone(48000, 300.0, 0.2);
        play(*rack, back, 960);
        requireNear(loudness(back, 24000), untouched, 0.01, "leaving the comparison restores the level");
        require(readingsOf(*rack)[kMatch] == kMatchOff, "and stops measuring");
    }
    // 400 毫秒整才有结论；太轻的不算数。
    const auto rack = rackWith(valuesOf(kPresets[0]));
    Samples warm = tone(960, 300.0, 0.2);
    play(*rack, warm, 960);
    compare(*rack, kDry, true);
    Samples hush = tone(96000, 300.0, amplitude(-58.0));
    play(*rack, hush, 960);
    require(readingsOf(*rack)[kMatch] == kMatchListening, "too quiet to judge");
    Samples talk = tone(19200 - 960, 300.0, 0.2);
    play(*rack, talk, 960);
    require(readingsOf(*rack)[kMatch] == kMatchListening, "not enough speech yet");
    talk = tone(960, 300.0, 0.2);
    play(*rack, talk, 960);
    require(readingsOf(*rack)[kMatch] == kMatchDone, "four hundred milliseconds are enough");
}

void checkShedding() {
    const auto rack = rackWith(valuesOf(kPresets[5]));
    Samples audio = speech(24000);
    play(*rack, audio, 960);
    rack->shed();
    compare(*rack, kPolished);
    const Samples source = speech(9600);
    audio = source;
    play(*rack, audio, 960);
    for (std::size_t i = 240; i < audio.size(); ++i) require(audio[i] == protect(source[i]), "a phone that cannot keep up hears the plain voice");
    rack->publish(programOf(valuesOf(kPresets[1]), 2));
    audio = source;
    play(*rack, audio, 960, 2);
    for (std::size_t i = 0; i < audio.size(); ++i) require(audio[i] == protect(source[i]), "and stays there for the rest of the session");
}

/** 参数停在 0 或者关掉某一级：和没有那一级一模一样。 */
void checkOffMeansOff() {
    const Samples source = speech(24000, 0.6f);
    Samples audio = source;
    play(*rackWith(plain()), audio, 960);
    requireNear(difference(audio, source), 0.0, 1.0e-6, "every stage off leaves the voice alone");
    // 先开后关，尾巴走完以后一点残留都没有。
    const auto rack = rackWith(valuesOf(kPresets[5]));
    Samples lead = speech(24000);
    play(*rack, lead, 960);
    rack->publish(programOf(plain(), 2));
    Samples settle = speech(1920);
    play(*rack, settle, 960);
    audio = source;
    play(*rack, audio, 960);
    requireNear(difference(audio, source), 0.0, 1.0e-6, "and so does every stage once it is switched off");
}

// ---------------------------------------------------------------- 其他模式

int race() {
    Latest<std::array<int, 64>> box;
    std::atomic<bool> stop{false};
    std::thread writer([&] {
        std::array<int, 64> value{};
        for (int i = 1; i <= 200000; ++i) {
            value.fill(i);
            box.publish(value);
        }
        stop.store(true);
    });
    int last = 0;
    std::array<int, 64> got{};
    for (bool finished = false; !finished;) {
        finished = stop.load();
        while (box.take(&got)) {
            require(got.front() > last, "only newer sets arrive");
            for (const int x : got) require(x == got.front(), "never half of one and half of another");
            last = got.front();
        }
    }
    writer.join();
    require(last == 200000, "the last set always arrives");

    const auto rack = rackWith(valuesOf(kPresets[0]), 960);
    stop.store(false);
    std::thread control([&] {
        for (int i = 0; i < 4000; ++i) {
            rack->publish(programOf(valuesOf(kPresets[static_cast<std::size_t>(i) % 6]), i + 2));
            compare(*rack, static_cast<Side>(i % 3), i % 2 == 0);
            if (i == 3500) rack->shed();
            std::this_thread::sleep_for(std::chrono::microseconds(50));
        }
        stop.store(true);
    });
    Samples block(960);
    std::int64_t at = 0;
    while (!stop.load()) {
        for (std::size_t i = 0; i < block.size(); ++i) block[i] = 0.3f * std::sin(static_cast<float>(i) * 0.03f);
        if (at % (960 * 50) == 0) rack->hush();
        rack->process(block.data(), block.size(), 1, at);
        for (const float x : block)
            if (!std::isfinite(x)) return 1;
        at += 960;
    }
    control.join();
    std::printf("rack pro race OK\n");
    return 0;
}

int countAllocations() {
#ifdef COUNT_ALLOCATIONS
    const auto rack = rackWith(valuesOf(kPresets[5]), 960);
    std::vector<Program> programs;
    for (std::size_t i = 0; i < 6; ++i) programs.push_back(programOf(i == 4 ? professional() : valuesOf(kPresets[i]), static_cast<std::int32_t>(i) + 2));
    Samples voice = speech(960 * 8);
    Samples block(960);
    std::array<std::int32_t, kReadingCount> readings{};
    rack->process(block.data(), block.size(), 1, 0);
    require(allocations.load() > 0, "the counter works");
    const long before = allocations.load();
    for (std::size_t i = 0; i < 5000; ++i) {
        std::copy(voice.begin() + static_cast<std::ptrdiff_t>(960 * (i % 8)), voice.begin() + static_cast<std::ptrdiff_t>(960 * (i % 8) + 960), block.begin());
        if (i % 3 == 0) rack->publish(programs[i % 6]);
        if (i % 7 == 0) {
            rack->status(readings.data());
            rack->compare(static_cast<std::uint32_t>(readings[kEpoch]), static_cast<Side>(i % 3), i % 2 == 0);
        }
        if (i % 500 == 499) rack->hush();
        rack->process(block.data(), block.size(), static_cast<std::int32_t>(i / 1000), static_cast<std::int64_t>(960 * i));
    }
    const long after = allocations.load();
    std::printf("rack pro allocations and frees in 5000 blocks: %ld\n", after - before);
    return after == before ? 0 : 1;
#else
    return 2;
#endif
}

int bench() {
    const auto median = [](RackPro& rack, bool switching) {
        std::vector<double> micros;
        const Samples voice = speech(960 * 64);
        const std::array<Program, 2> programs{{programOf(valuesOf(kPresets[1]), 2), programOf(valuesOf(kPresets[5]), 3)}};
        Samples block(960);
        for (std::size_t i = 0; i < 400; ++i) {
            std::copy(voice.begin() + static_cast<std::ptrdiff_t>(960 * (i % 64)), voice.begin() + static_cast<std::ptrdiff_t>(960 * (i % 64) + 960), block.begin());
            if (switching) rack.publish(programs[i % 2]);
            const auto start = std::chrono::steady_clock::now();
            rack.process(block.data(), block.size(), 1, 0);
            micros.push_back(std::chrono::duration<double, std::micro>(std::chrono::steady_clock::now() - start).count());
        }
        std::sort(micros.begin(), micros.end());
        return std::array<double, 2>{{micros[200], micros[395]}};
    };
    std::printf("RackPro 占 %zu 字节；一块 960 个样本（20 毫秒）\n", sizeof(RackPro));
    for (const Preset& preset : kPresets) {
        const auto rack = rackWith(valuesOf(preset), 960);
        const auto cost = median(*rack, false);
        std::printf("%-6s 中位 %.1f 微秒，p99 %.1f 微秒\n", preset.name, cost[0], cost[1]);
    }
    const auto whole = rackWith(professional(), 960);
    const auto most = median(*whole, false);
    std::printf("十段均衡 + 空气感 中位 %.1f 微秒，p99 %.1f 微秒\n", most[0], most[1]);
    const auto busy = rackWith(valuesOf(kPresets[5]), 960);
    const auto cost = median(*busy, true);
    std::printf("每块都在换参数 中位 %.1f 微秒，p99 %.1f 微秒\n", cost[0], cost[1]);
    return 0;
}

}  // namespace

int main(int argc, char** argv) {
    const char* const mode = argc > 1 ? argv[1] : "";
    const auto verdict = [](int code) { return failures > 0 ? 1 : code; };
    if (std::strcmp(mode, "race") == 0) return verdict(race());
    if (std::strcmp(mode, "alloc") == 0) return verdict(countAllocations());
    if (std::strcmp(mode, "bench") == 0) return verdict(bench());
    checkPresetCurves();
    checkDynamics();
    checkLikeTheOldRack();
    checkHeadroom();
    checkProfessionalEqualizer();
    checkTrueHeadroom();
    checkKnee();
    checkAir();
    checkBlockSizes();
    checkFades();
    checkThousandSwitches();
    checkProtection();
    checkRefusals();
    checkNothingSurvivesAPause();
    checkNewVoiceStartsAtItsFirstSample();
    checkBlindLevels();
    checkShedding();
    checkOffMeansOff();
    if (failures > 0) {
        std::fprintf(stderr, "rack pro selftest: %d of %d checks failed\n", failures, checks);
        return 1;
    }
    std::printf("rack pro selftest OK (%d checks)\n", checks);
    return 0;
}
