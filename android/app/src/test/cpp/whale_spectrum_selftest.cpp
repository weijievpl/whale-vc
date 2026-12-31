/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
// T-226 主机自测（只在单测里编译，不进 APK）：两种频谱前端。
//
//   不带参数   和一份照定义硬算的参考逐点对，由 AddressSanitizer / UBSan / LeakSanitizer 盯着；
//              最后打印全部结果的指纹：便携的那一支和 NEON 那一支必须一样；
//   race       两种前端各在一条线程上同时算，第三条线程不停地开和关，由 ThreadSanitizer 盯着；
//   alloc      数一数建好以后还有没有分配或释放内存；
//   bench      打印一窗要算多久，供审查对照（不做快慢断言）。
#include "whale_spectrum.hpp"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <limits>
#include <memory>
#include <new>
#include <string>
#include <thread>
#include <utility>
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

using whale_spectrum::AstraMel;
using whale_spectrum::KaldiFbank;
using Samples = std::vector<float>;
using Real = long double;

constexpr Real kPi = 3.141592653589793238462643383279502884L;
constexpr double kAllowed = 1e-5;

int checks = 0;
int failures = 0;

void require(bool ok, const char* what) {
    ++checks;
    if (!ok && ++failures <= 40) std::fprintf(stderr, "FAILED: %s\n", what);
}

// ---------------------------------------------------------------- 声音，和 tools/spectrum_reference.py 一样

std::vector<double> noise(int n, std::int64_t seed) {
    std::vector<double> out(static_cast<std::size_t>(n));
    std::int64_t x = seed;
    for (double& v : out) {
        x = (x * 1103515245 + 12345) & 0x7FFFFFFF;
        v = static_cast<double>(x) / 1073741824.0 - 1.0;
    }
    return out;
}

template <typename At>
Samples make(int n, At&& at) {
    Samples out(static_cast<std::size_t>(n));
    for (int i = 0; i < n; ++i) out[static_cast<std::size_t>(i)] = static_cast<float>(at(i));
    return out;
}

Samples speech(int n) {
    const std::vector<double> hiss = noise(n, 77);
    constexpr double poles[3][2] = {{1.90, 0.93}, {1.62, 0.90}, {0.75, 0.85}};
    double state[3][2] = {};
    int wait = 0;
    return make(n, [&](int i) {
        double push = 0.002 * hiss[static_cast<std::size_t>(i)];
        if (wait == 0) {
            push += 1.0;
            wait = 70 + i / 1600 % 5 * 9;
        }
        --wait;
        double total = 0.0;
        for (int k = 0; k < 3; ++k) {
            const double now = push + poles[k][0] * state[k][0] - poles[k][1] * state[k][1];
            state[k][1] = state[k][0];
            state[k][0] = now;
            total += now;
        }
        const double ramp = std::min({1.0, i / 2000.0, (n - 1 - i) / 2000.0});
        return i >= 9600 && i < 12800 ? 0.0 : 0.04 * ramp * total;
    });
}

using Named = std::pair<std::string, Samples>;

std::vector<Named> signals(int n) {
    const std::vector<double> hiss = noise(n, 12345);
    const auto at = [&](int i) { return hiss[static_cast<std::size_t>(i)]; };
    double a = 0.0;
    double b = 0.03;
    std::vector<Named> all;
    all.emplace_back("silence", make(n, [](int) { return 0.0; }));
    all.emplace_back("tone", make(n, [&](int) {
        const double now = a;
        const double next = 1.9925 * b - a;
        a = b;
        b = next;
        return now;
    }));
    all.emplace_back("noise", make(n, [&](int i) { return 0.5 * at(i); }));
    all.emplace_back("full", make(n, [](int i) { return i / 37 % 2 == 0 ? 1.0 : -1.0; }));
    all.emplace_back("faint", make(n, [&](int i) { return 0.00001 * at(i); }));
    all.emplace_back("offset", make(n, [&](int i) { return 0.3 + 0.01 * at(i); }));
    return all;
}

std::vector<Named> forAstra() {
    std::vector<Named> all = signals(16320);
    all.emplace_back("speech", speech(26240));
    // 比一窗短的、正好在镜像边界上的、只剩一帧的。
    const std::vector<double> hiss = noise(1700, 12345);
    for (const int n : {0, 1, 159, 160, 300, 512, 513, 514, 1024, 1700}) {
        all.emplace_back("short " + std::to_string(n), make(n, [&](int i) { return 0.5 * hiss[static_cast<std::size_t>(i)]; }));
    }
    return all;
}

std::vector<Named> forKaldi() {
    std::vector<Named> all = signals(KaldiFbank::kSamples);
    all.emplace_back("speech", speech(KaldiFbank::kSamples));
    return all;
}

// ---------------------------------------------------------------- 照定义硬算的参考：不用快速变换，四倍长的尾数

/** 实数 x 的第 0..half 个频点的功率，一个一个照定义加。 */
std::vector<Real> powers(const std::vector<Real>& x, int length, int half) {
    static std::vector<std::pair<Real, Real>> turns;
    if (static_cast<int>(turns.size()) != length) {
        turns.clear();
        for (int k = 0; k < length; ++k) turns.emplace_back(std::cos(2 * kPi * k / length), std::sin(2 * kPi * k / length));
    }
    std::vector<Real> out;
    for (int k = 0; k <= half; ++k) {
        Real re = 0;
        Real im = 0;
        int at = 0;
        for (const Real v : x) {
            re += v * turns[static_cast<std::size_t>(at)].first;
            im -= v * turns[static_cast<std::size_t>(at)].second;
            at = (at + k) % length;
        }
        out.push_back(re * re + im * im);
    }
    return out;
}

Real slaneyMel(Real hz) { return hz < 1000 ? hz * 3 / 200 : 15 + 27 * std::log(hz / 1000) / std::log(6.4L); }
Real slaneyHz(Real mel) { return mel < 15 ? mel * 200 / 3 : 1000 * std::exp((mel - 15) * std::log(6.4L) / 27); }

/** 第 j 帧的 128 个数。 */
std::vector<double> astraReference(const Samples& pcm, int j) {
    const int samples = static_cast<int>(pcm.size());
    const int length = std::max(samples, 513);
    std::vector<Real> x;
    for (int i = 0; i < 1024; ++i) {
        int at = j * 160 - 512 + i;
        if (at < 0) at = -at;
        if (at >= length) at = 2 * (length - 1) - at;
        const Real v = at < samples ? static_cast<Real>(pcm[static_cast<std::size_t>(at)]) : 0;
        x.push_back(v * (1 - std::cos(2 * kPi * i / 1024)) / 2);
    }
    const std::vector<Real> power = powers(x, 1024, 512);
    const Real from = slaneyMel(20);
    const Real step = (slaneyMel(8000) - from) / 129;
    std::vector<double> out;
    for (int m = 0; m < 128; ++m) {
        const Real left = slaneyHz(from + m * step);
        const Real middle = slaneyHz(from + (m + 1) * step);
        const Real right = slaneyHz(from + (m + 2) * step);
        Real sum = 0;
        for (int k = 0; k <= 512; ++k) {
            const Real hz = k * 15.625L;
            const Real weight = std::min((hz - left) / (middle - left), (right - hz) / (right - middle));
            if (weight > 0) sum += weight * std::sqrt(power[static_cast<std::size_t>(k)] + 1e-6L);
        }
        out.push_back(static_cast<double>(std::log(std::max(sum * 2 / (right - left), 1e-5L))));
    }
    return out;
}

std::vector<double> kaldiReference(const Samples& pcm) {
    const auto mel = [](Real hz) { return 1127 * std::log(1 + hz / 700); };
    const Real from = mel(20);
    const Real step = (mel(8000) - from) / 81;
    std::vector<Real> all;
    std::vector<Real> mean(80, 0);
    for (int j = 0; j < 148; ++j) {
        const float* const at = pcm.data() + j * 160;
        Real level = 0;
        for (int i = 0; i < 400; ++i) level += static_cast<Real>(at[i]) / 400;
        std::vector<Real> x;
        for (int i = 0; i < 400; ++i) {
            const Real now = static_cast<Real>(at[i]) - level;
            const Real before = static_cast<Real>(at[std::max(i - 1, 0)]) - level;
            x.push_back((now - 0.97L * before) * std::pow((1 - std::cos(2 * kPi * i / 399)) / 2, 0.85L));
        }
        const std::vector<Real> power = powers(x, 512, 255);
        for (int b = 0; b < 80; ++b) {
            Real sum = 0;
            for (int k = 0; k < 256; ++k) {
                const Real place = (mel(k * 31.25L) - from) / step - b;
                const Real weight = std::min(place, 2 - place);
                if (weight > 0) sum += weight * power[static_cast<std::size_t>(k)];
            }
            const Real v = std::log(std::max(sum, static_cast<Real>(std::numeric_limits<float>::epsilon())));
            all.push_back(v);
            mean[static_cast<std::size_t>(b)] += v / 148;
        }
    }
    std::vector<double> out;
    for (std::size_t i = 0; i < all.size(); ++i) out.push_back(static_cast<double>(all[i] - mean[i % 80]));
    return out;
}

// ---------------------------------------------------------------- 被测的两台前端

/** 第 m 带第 j 帧在 [m × 帧数 + j]。 */
Samples astra(AstraMel& front, const Samples& pcm) {
    const int samples = static_cast<int>(pcm.size());
    const int total = AstraMel::frames(samples);
    Samples out(static_cast<std::size_t>(total) * AstraMel::kBands, 777.0F);
    const int got = front.run(
        samples,
        [&](int from, int count, float* to) {
            require(from >= 0 && count > 0 && from + count <= samples, "只读录音里有的样本");
            std::copy_n(pcm.data() + from, count, to);
        },
        [&](int first, int count, const float* mel) {
            for (int m = 0; m < AstraMel::kBands; ++m) std::copy_n(mel + m * count, count, out.data() + m * total + first);
        });
    require(got == total, "帧数");
    return out;
}

Samples kaldi(KaldiFbank& front, const Samples& pcm) {
    std::copy_n(pcm.data(), KaldiFbank::kSamples, front.samples());
    front.run();
    return Samples(front.features(), front.features() + KaldiFbank::kFrames * KaldiFbank::kBands);
}

bool same(const Samples& a, const Samples& b) {
    return a.size() == b.size() && std::memcmp(a.data(), b.data(), a.size() * sizeof(float)) == 0;
}

/** 到目前为止最大的误差；有一个不是数，就一直是无穷大，后面再准也盖不掉。 */
double worse(double worst, double gap) {
    return std::isfinite(gap) ? std::max(worst, gap) : std::numeric_limits<double>::infinity();
}

void compareWithDefinition() {
    const auto astraFront = std::make_unique<AstraMel>();
    const auto kaldiFront = std::make_unique<KaldiFbank>();
    double worst = 0.0;
    for (const auto& [name, pcm] : forAstra()) {
        const Samples got = astra(*astraFront, pcm);
        const int total = static_cast<int>(got.size()) / AstraMel::kBands;
        double error = 0.0;
        for (int j = 0; j < total; ++j) {
            const std::vector<double> want = astraReference(pcm, j);
            for (int m = 0; m < AstraMel::kBands; ++m) {
                error = worse(error, std::fabs(static_cast<double>(got[static_cast<std::size_t>(m * total + j)]) - want[static_cast<std::size_t>(m)]));
            }
        }
        require(error < kAllowed, ("astra-mel-v1 " + name).c_str());
        std::printf("astra-mel-v1 %-10s max error %.2e\n", name.c_str(), error);
        worst = std::max(worst, error);
    }
    for (const auto& [name, pcm] : forKaldi()) {
        const Samples got = kaldi(*kaldiFront, pcm);
        const std::vector<double> want = kaldiReference(pcm);
        require(want.size() == got.size(), "kaldi80-v1 长度");
        double error = 0.0;
        for (std::size_t i = 0; i < want.size(); ++i) {
            error = worse(error, std::fabs(static_cast<double>(got[i]) - want[i]));
        }
        require(error < kAllowed, ("kaldi80-v1 " + name).c_str());
        std::printf("kaldi80-v1   %-10s max error %.2e\n", name.c_str(), error);
        worst = std::max(worst, error);
    }
    std::printf("worst error against the definition: %.2e\n", worst);
}

/** 自己写的对数，从下限到很大的数，尾数的两头和 1 附近都要对。 */
void logarithm() {
    double worst = 0.0;
    const auto gap = [](double got, double x) { return std::fabs(got - std::log(x)) / std::max(1.0, std::fabs(std::log(x))); };
    const auto check = [&](double a, double b) {
        const double both[2] = {a, b};
        const auto got = whale_simd::naturalLog(whale_simd::load(both));
        worst = worse(worse(worst, gap(whale_simd::low(got), a)), gap(whale_simd::high(got), b));
    };
    for (double v = 1e-7; v < 1e299; v *= 1.0007) check(v, 1.0 / v);
    for (int i = -2000; i <= 2000; ++i) {
        const double near = i * 1e-9;
        check(1.0 + near, std::sqrt(0.5) * (1.0 + near));
        check(2.0 + near, std::sqrt(2.0) * (1.0 + near));
    }
    require(worst < 2e-15, "对数的误差");
    std::printf("log relative error: %.1e\n", worst);
}

/** 不是数的样本不会被下限盖住；没碰到它的帧照旧。 */
void badNumbersShow() {
    const auto astraFront = std::make_unique<AstraMel>();
    const auto kaldiFront = std::make_unique<KaldiFbank>();
    for (const float bad : {std::numeric_limits<float>::quiet_NaN(), std::numeric_limits<float>::infinity()}) {
        Samples pcm(16320, 0.1F);
        const Samples clean = astra(*astraFront, pcm);
        pcm[8000] = bad;  // 第 50 帧的正中间
        const Samples got = astra(*astraFront, pcm);
        const std::size_t row = 64 * 103;
        require(!std::isfinite(got[row + 50]), "碰到坏样本的帧算出来也得是坏的");
        require(got[row + 40] == clean[row + 40] && got[row + 60] == clean[row + 60], "没碰到的帧不受影响");
        require(same(astra(*astraFront, Samples(16320, 0.1F)), clean), "下一窗是干净的");

        Samples talk = speech(KaldiFbank::kSamples);
        talk[12000] = bad;
        const Samples features = kaldi(*kaldiFront, talk);
        require(std::none_of(features.begin(), features.end(), [](float v) { return std::isfinite(v); }), "减过平均，整窗都不能用");
        require(same(kaldi(*kaldiFront, speech(KaldiFbank::kSamples)), kaldi(*std::make_unique<KaldiFbank>(), speech(KaldiFbank::kSamples))), "下一窗是干净的");
    }
}

/** 几台前端交错着用，和各用各的一样；擦过以后什么也不剩。 */
void instancesShareNothing() {
    const Samples loud = signals(16320)[2].second;
    const Samples talk = speech(26240);
    const Samples brief(talk.begin(), talk.begin() + KaldiFbank::kSamples);
    const auto a = std::make_unique<AstraMel>();
    const auto b = std::make_unique<AstraMel>();
    const auto c = std::make_unique<KaldiFbank>();
    const auto d = std::make_unique<KaldiFbank>();
    const Samples first = astra(*a, loud);
    const Samples second = astra(*b, talk);
    const Samples third = kaldi(*c, brief);
    for (int round = 0; round < 3; ++round) {
        require(same(astra(*b, loud), first), "AstraF0 换着用");
        require(same(kaldi(*d, brief), third), "CAM++ 换着用");
        require(same(astra(*a, talk), second), "AstraF0 换着用");
        require(same(kaldi(*c, brief), third), "CAM++ 换着用");
    }
    c->wipe();
    require(std::all_of(c->samples(), c->samples() + KaldiFbank::kSamples, [](float v) { return v == 0.0F; }), "声音擦掉了");
    require(std::all_of(c->features(), c->features() + 148 * 80, [](float v) { return v == 0.0F; }), "声谱擦掉了");
    require(same(kaldi(*c, brief), third), "擦过还能接着用");
}

std::uint64_t digest() {
    std::uint64_t hash = 0xCBF29CE484222325ULL;
    const auto add = [&](const Samples& values) {
        for (const float v : values) {
            std::uint32_t bits;
            std::memcpy(&bits, &v, sizeof bits);
            hash = (hash ^ bits) * 0x100000001B3ULL;
        }
    };
    const auto astraFront = std::make_unique<AstraMel>();
    const auto kaldiFront = std::make_unique<KaldiFbank>();
    for (const auto& [name, pcm] : forAstra()) add(astra(*astraFront, pcm));
    for (const auto& [name, pcm] : forKaldi()) add(kaldi(*kaldiFront, pcm));
    return hash;
}

int race() {
    const Samples window = signals(16320)[2].second;
    const Samples talk = speech(KaldiFbank::kSamples);
    const Samples wantAstra = astra(*std::make_unique<AstraMel>(), window);
    const Samples wantKaldi = kaldi(*std::make_unique<KaldiFbank>(), talk);
    std::atomic<int> wrong{0};
    std::atomic<bool> done{false};
    // 这里不能用 require：它的计数不是给多条线程用的。
    std::thread pitch([&] {
        const auto front = std::make_unique<AstraMel>();
        for (int i = 0; i < 60; ++i) {
            Samples out(103 * 128);
            front->run(
                16320, [&](int from, int count, float* to) { std::copy_n(window.data() + from, count, to); },
                [&](int, int, const float* mel) { std::copy_n(mel, out.size(), out.data()); });
            if (!same(out, wantAstra)) ++wrong;
        }
    });
    std::thread side([&] {
        const auto front = std::make_unique<KaldiFbank>();
        for (int i = 0; i < 60; ++i) {
            if (!same(kaldi(*front, talk), wantKaldi)) ++wrong;
        }
    });
    std::thread churn([&] {
        while (!done.load()) {
            const auto one = std::make_unique<AstraMel>();
            const auto two = std::make_unique<KaldiFbank>();
            if (!same(kaldi(*two, talk), wantKaldi)) ++wrong;
        }
    });
    pitch.join();
    side.join();
    done = true;
    churn.join();
    if (wrong != 0) {
        std::fprintf(stderr, "FAILED: %d windows differ under load\n", wrong.load());
        return 1;
    }
    std::printf("spectrum race OK\n");
    return 0;
}

#ifdef COUNT_ALLOCATIONS
int countAllocations() {
    const Samples window = signals(16320)[2].second;
    const Samples talk = speech(KaldiFbank::kSamples);
    Samples out(103 * 128);
    const auto astraFront = std::make_unique<AstraMel>();
    const auto kaldiFront = std::make_unique<KaldiFbank>();
    const long before = allocations;
    for (int i = 0; i < 200; ++i) {
        astraFront->run(
            16320, [&](int from, int count, float* to) { std::copy_n(window.data() + from, count, to); },
            [&](int, int, const float* mel) { std::copy_n(mel, out.size(), out.data()); });
        std::copy_n(talk.data(), KaldiFbank::kSamples, kaldiFront->samples());
        kaldiFront->run();
    }
    const long count = allocations - before;
    std::printf("spectrum allocations and frees in 200 windows: %ld\n", count);
    return count == 0 ? 0 : 1;
}
#endif

/** 中位数，微秒。 */
template <typename Work>
double cost(Work&& work) {
    std::vector<double> spent;
    for (int i = 0; i < 400; ++i) {
        const auto from = std::chrono::steady_clock::now();
        work();
        spent.push_back(std::chrono::duration<double, std::micro>(std::chrono::steady_clock::now() - from).count());
    }
    std::nth_element(spent.begin(), spent.begin() + 200, spent.end());
    return spent[200];
}

int bench() {
    const Samples window = signals(16320)[2].second;
    Samples out(103 * 128);
    const auto astraFront = std::make_unique<AstraMel>();
    const auto kaldiFront = std::make_unique<KaldiFbank>();
    std::copy_n(speech(KaldiFbank::kSamples).data(), KaldiFbank::kSamples, kaldiFront->samples());
    const double mel = cost([&] {
        astraFront->run(
            16320, [&](int from, int count, float* to) { std::copy_n(window.data() + from, count, to); },
            [&](int, int, const float* values) { std::copy_n(values, out.size(), out.data()); });
    });
    const double fbank = cost([&] { kaldiFront->run(); });
    std::printf("astra-mel-v1 %.0f us per 1.02 s window, kaldi80-v1 %.0f us per 1.5 s window\n", mel, fbank);
    return 0;
}

}  // namespace

int main(int argc, char** argv) {
    const std::string mode = argc > 1 ? argv[1] : "";
    if (mode == "race") return race();
    if (mode == "bench") return bench();
#ifdef COUNT_ALLOCATIONS
    if (mode == "alloc") return countAllocations();
#endif
    logarithm();
    compareWithDefinition();
    badNumbersShow();
    instancesShareNothing();
    if (failures != 0) {
        std::fprintf(stderr, "%d of %d checks failed\n", failures, checks);
        return 1;
    }
    std::printf("digest %016llx\n", static_cast<unsigned long long>(digest()));
    std::printf("spectrum selftest OK (%d checks)\n", checks);
    return 0;
}
