/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
// T-134 ① 主机自测（只在单测里编译，不进 APK）：直接跑出货的 UVB 内核，由 AddressSanitizer / UBSan / LeakSanitizer 盯着。
// 每个缓冲都按「合法的最小长度」单独分配，多读或多写一个样本就会当场报错退出。
// 滤波、找周期、过渡三步各与朴素写法或解析式对照一遍。
#include "whale_uvb_blend.hpp"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <limits>
#include <vector>

namespace {

namespace uvb = whale_uvb;
using Samples = std::vector<float>;

int checks = 0;

void require(bool ok, const char* what) {
    ++checks;
    if (!ok) {
        std::fprintf(stderr, "FAILED: %s\n", what);
        std::exit(1);
    }
}

bool sameBits(const Samples& a, const Samples& b) {
    return a.size() == b.size() && std::memcmp(a.data(), b.data(), a.size() * sizeof(float)) == 0;
}

std::uint64_t state = 0x9E3779B97F4A7C15ULL;

float uniform() {
    state ^= state << 13;
    state ^= state >> 7;
    state ^= state << 17;
    return static_cast<float>(static_cast<double>(state >> 40) / 8388608.0 - 1.0);
}

enum class Kind { kNoise, kLoudNoise, kVoice, kTurns, kSilence, kDc, kTiny, kNan, kInfinite, kHuge, kAbsurd };

constexpr Kind kKinds[] = {Kind::kNoise,   Kind::kLoudNoise, Kind::kVoice, Kind::kTurns, Kind::kSilence, Kind::kDc,
                           Kind::kTiny,    Kind::kNan,       Kind::kInfinite, Kind::kHuge, Kind::kAbsurd};

/** 内核必须原样退回的输入。 */
bool rejectedKind(Kind kind) { return kind == Kind::kNan || kind == Kind::kInfinite || kind == Kind::kAbsurd; }

/** 一条带泛音的 150 Hz 声音，从第 at 个样本起。 */
float voice(int at) {
    const double t = static_cast<double>(at) / 48000.0;
    double sum = 0.0;
    for (int h = 1; h <= 8; ++h) sum += std::sin(942.4777960769379 * static_cast<double>(h) * t) / static_cast<double>(h);
    return static_cast<float>(0.15 * sum);
}

Samples make(int n, Kind kind) {
    Samples v(static_cast<std::size_t>(n));
    for (int i = 0; i < n; ++i) {
        float x = 0.0F;
        switch (kind) {
            case Kind::kNoise: x = 0.1F * uniform(); break;
            case Kind::kLoudNoise: x = 1.4F * uniform(); break;
            case Kind::kVoice: x = voice(i) + 0.001F * uniform(); break;
            // 每 40 ms 换一种：静音、浊音、清音轮流来，门不停地开关。
            case Kind::kTurns: x = i / 1920 % 3 == 0 ? 0.0F : i / 1920 % 3 == 1 ? voice(i) : 0.2F * uniform(); break;
            case Kind::kSilence: x = 0.0F; break;
            case Kind::kDc: x = 0.99F; break;
            case Kind::kTiny: x = 1.0e-42F; break;
            case Kind::kNan: x = i % 97 == 3 ? std::numeric_limits<float>::quiet_NaN() : 0.1F * uniform(); break;
            case Kind::kInfinite: x = i % 97 == 5 ? -std::numeric_limits<float>::infinity() : 0.1F * uniform(); break;
            case Kind::kHuge: x = 900.0F * uniform(); break;
            case Kind::kAbsurd: x = 1.0e17F * uniform(); break;
        }
        v[static_cast<std::size_t>(i)] = x;
    }
    return v;
}

float peak(const Samples& v) {
    float top = 0.0F;
    for (const float x : v) top = std::max(top, std::fabs(x));
    return top;
}

/** 连着处理几块；声音是一整条，窗口逐块往后挪，和引擎里一样。 */
void checkBlocks(int hops, int blocks, Kind mic, Kind model, int misalign) {
    const int count = hops * uvb::kHop;
    const Samples whole = make(blocks * count + 2 * uvb::kMargin, mic);
    const Samples made = make(blocks * count + uvb::kHalf, model);
    Samples memory(static_cast<std::size_t>(uvb::memoryFloats(hops)));
    const bool rejected = rejectedKind(mic) || rejectedKind(model);
    bool closed = true;
    for (int b = 0; b < blocks; ++b) {
        const auto shift = static_cast<std::size_t>(misalign);
        // 开头多空出 misalign 个样本：换一种对齐方式，末尾仍然紧贴着缓冲边界。
        Samples window(shift);
        window.insert(window.end(), whole.begin() + b * count, whole.begin() + (b + 1) * count + 2 * uvb::kMargin);
        Samples samples(shift);
        samples.insert(samples.end(), made.begin() + b * count, made.begin() + (b + 1) * count);
        const Samples before = samples;
        const Samples next(made.begin() + (b + 1) * count, made.begin() + (b + 1) * count + uvb::kHalf);
        uvb::Block in{};
        in.samples = samples.data() + shift;
        in.next = next.data();
        in.voice = window.data() + shift;
        in.hops = hops;
        in.fresh = b == 0;
        in.open = b % 5 < 3;  // 连着关两块：第二块必须原样
        const uvb::Report report = uvb::blend(in, memory.data());
        require(report.accepted == !rejected, "bad input is rejected, good input is not");
        if (!report.accepted) {
            require(sameBits(samples, before), "a rejected block is left alone");
            require(std::all_of(memory.begin(), memory.begin() + uvb::detail::kStateFloats, [](float x) { return !(x < 0.0F) && !(x > 0.0F); }),
                    "a rejected block clears the state");
            continue;
        }
        require(report.consonants >= 0 && report.breaths >= 0 && report.consonants + report.breaths <= hops, "hop counts");
        require(std::all_of(samples.begin(), samples.end(), [](float x) { return std::isfinite(x); }), "output is finite");
        require(peak(samples) <= std::max(0.98F, peak(before)) * 1.000001F, "never louder than the ceiling or the model itself");
        if (closed && !in.open) require(sameBits(samples, before), "switched off means untouched");
        if (mic == Kind::kSilence || mic == Kind::kTiny || mic == Kind::kDc) {
            require(sameBits(samples, before), "a silent microphone changes nothing");
        }
        closed = !in.open;
    }
}

/** 只有块后那 1 ms 里混进坏样本，也不能流进输出。 */
void checkBadLookahead() {
    const Samples window = make(uvb::kHop + 2 * uvb::kMargin, Kind::kNoise);
    const Samples before = make(uvb::kHop, Kind::kNoise);
    for (const float bad : {std::numeric_limits<float>::quiet_NaN(), std::numeric_limits<float>::infinity()}) {
        Samples samples = before;
        Samples next(static_cast<std::size_t>(uvb::kHalf));
        next.back() = bad;
        Samples memory(static_cast<std::size_t>(uvb::memoryFloats(1)));
        uvb::Block in{};
        in.samples = samples.data();
        in.next = next.data();
        in.voice = window.data();
        in.hops = 1;
        in.open = true;
        require(!uvb::blend(in, memory.data()).accepted && sameBits(samples, before), "bad look-ahead is rejected");
    }
}

double response(const float* half, int length, double hertz) {
    double sum = static_cast<double>(half[0]);
    for (int j = 1; j <= length; ++j) {
        sum += 2.0 * static_cast<double>(half[j]) * std::cos(6.283185307179586 * hertz * static_cast<double>(j) / 48000.0);
    }
    return sum;
}

void checkFilters() {
    const uvb::detail::Filters& f = uvb::detail::filters();
    for (int hz = 0; hz <= 24000; hz += 50) {
        const double band = response(f.band, uvb::kHalf, static_cast<double>(hz));
        const double low = response(f.low + uvb::detail::kLowHalf, uvb::detail::kLowHalf, static_cast<double>(hz));
        if (hz <= 3000 || hz >= 17000) require(std::fabs(band) < 0.003, "outside the band everything stays the model's");
        if (hz >= 5500 && hz <= 14500) require(std::fabs(band - 1.0) < 0.002, "inside the band the replacement is complete");
        if (hz == 4000 || hz == 16000) require(std::fabs(band - 0.5) < 0.01, "crossover point");
        if (hz <= 800) require(std::fabs(low - 1.0) < 0.004, "speech band passes");
        if (hz >= 1800) require(std::fabs(low) < 0.002, "nothing aliases into the speech band");
    }
    for (int j = 1; j <= uvb::detail::kLowHalf; ++j) {
        require(!(f.low[uvb::detail::kLowHalf - j] < f.low[uvb::detail::kLowHalf + j]) &&
                    !(f.low[uvb::detail::kLowHalf - j] > f.low[uvb::detail::kLowHalf + j]),
                "linear phase");
    }
    const Samples source = make(2 * uvb::kHalf + 263, Kind::kNoise);
    Samples all(263);
    uvb::detail::bandPass(source.data() + uvb::kHalf, f.band, 263, all.data());
    for (std::size_t i = 0; i < all.size(); ++i) {
        double expected = 0.0;
        for (int j = -uvb::kHalf; j <= uvb::kHalf; ++j) {
            expected += static_cast<double>(source[i + static_cast<std::size_t>(uvb::kHalf + j)]) * static_cast<double>(f.band[std::abs(j)]);
        }
        require(std::fabs(static_cast<double>(all[i]) - expected) < 1e-6, "band-pass equals the plain convolution");
        Samples one(1);
        uvb::detail::bandPass(source.data() + uvb::kHalf + i, f.band, 1, one.data());
        require(std::memcmp(&one[0], &all[i], sizeof(float)) == 0, "grouped and single samples agree");
    }
}

void checkPeriodicity() {
    constexpr int kSize = uvb::detail::kWindow;
    for (int round = 0; round < 400; ++round) {
        // 周期 2–16.75 ms 的脉冲串，掺进越来越多的噪声。
        const int period = uvb::detail::kMinLag + round % (uvb::detail::kMaxLag - uvb::detail::kMinLag + 1);
        const float dirt = static_cast<float>(round % 8) * 0.12F;
        Samples x(static_cast<std::size_t>(kSize));
        for (int i = 0; i < kSize; ++i) x[static_cast<std::size_t>(i)] = (i % period < 2 ? 0.5F : -0.05F) + dirt * uniform();
        double best = 0.0;
        for (int lag = uvb::detail::kMinLag; lag <= uvb::detail::kMaxLag; ++lag) {
            double product = 0.0;
            double head = 0.0;
            double tail = 0.0;
            for (int i = 0; i + lag < kSize; ++i) {
                const double a = static_cast<double>(x[static_cast<std::size_t>(i)]);
                const double b = static_cast<double>(x[static_cast<std::size_t>(i + lag)]);
                product += a * b;
                head += a * a;
                tail += b * b;
            }
            best = std::max(best, product / std::sqrt(head * tail));
        }
        const double found = static_cast<double>(uvb::detail::periodicity(x.data()));
        if (best < 0.6999) require(std::fabs(found - best) < 1e-4, "periodicity equals the plain search");
        if (best > 0.7001) require(found > 0.6999, "stopping early never misses a period");
        if (round % 8 == 0) require(best > 0.99, "a clean pulse train is periodic");
    }
    const Samples silent(static_cast<std::size_t>(kSize));
    require(!(uvb::detail::periodicity(silent.data()) > 0.0F), "silence has no period");
}

void checkCrossfade() {
    constexpr int kSamples = uvb::kHop / 2;
    const Samples ones(static_cast<std::size_t>(kSamples), 1.0F);
    const Samples nothing(static_cast<std::size_t>(kSamples));
    struct Move {
        float from;
        float to;
    };
    for (const Move& m : {Move{0.0F, 0.0F}, Move{0.0F, 1.0F}, Move{1.0F, 1.0F}, Move{0.7F, 0.2F}}) {
        Samples voiceOnly(static_cast<std::size_t>(kSamples));
        uvb::detail::crossfade(ones.data(), voiceOnly.data(), m.from, m.to, 1.0F, 0.0F);
        Samples modelOnly = ones;
        uvb::detail::crossfade(nothing.data(), modelOnly.data(), m.from, m.to, 1.0F, 0.0F);
        for (std::size_t i = 0; i < voiceOnly.size(); ++i) {
            const double a = static_cast<double>(voiceOnly[i]);
            const double b = 1.0 + static_cast<double>(modelOnly[i]);
            require(std::fabs(a * a + b * b - 1.0) < 1e-5, "power complementary");
        }
        const double start = static_cast<double>(m.from);
        require(std::fabs(static_cast<double>(voiceOnly[0]) - start * std::sqrt(3.0 - 2.0 * start)) < 1e-6, "starts where the last one ended");
    }
}

}  // namespace

int main() {
    checkFilters();
    checkPeriodicity();
    checkCrossfade();
    checkBadLookahead();
    for (const Kind mic : kKinds) {
        for (const Kind model : kKinds) {
            for (const int hops : {1, 2, 9}) checkBlocks(hops, 9, mic, model, hops % 4);
        }
    }
    // 四档的真实块长，加上内核接受的最长一块。
    for (const int hops : {50, 60, 80, 100, uvb::kMaxHops}) {
        checkBlocks(hops, 5, Kind::kTurns, Kind::kNoise, 0);
        checkBlocks(hops, 5, Kind::kNoise, Kind::kTurns, 3);
        checkBlocks(hops, 5, Kind::kTurns, Kind::kLoudNoise, 1);
    }
    std::printf("uvb selftest OK: %d checks\n", checks);
    return 0;
}
