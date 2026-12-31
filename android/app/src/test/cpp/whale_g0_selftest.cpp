/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
// T-187 G0 主机自测（只在单测里编译，不进 APK）：直接跑出货的内核，由 AddressSanitizer / UBSan / LeakSanitizer 盯着。
// 电脑没有半精度指令，这里用「每算一步就舍入到 11 位有效数字」来模拟，内核代码是同一份模板。
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <vector>

#include "whale_g0_kernels.hpp"
#include "whale_g0_stage.hpp"

namespace {

using Samples = std::vector<float>;
using whale_g0::Engine;
using whale_g0::kBlocks;
using whale_g0::kConvs;
using whale_g0::kDirect;
using whale_g0::kFast;
using whale_g0::kUnits;
using whale_g0::Method;

/** 模拟半精度：存成 float，每一步都舍入；乘加合着只舍入一次。 */
struct SoftHalfLanes {
    using F = g0::FloatLanes;
    using Scalar = float;
    using Vec = F::Vec;
    static float scalar(float v) { return cut(v); }
    static float cut(float v) {
        const float c = v * 8193.0F;
        return c - (c - v);
    }
    static Vec cut(Vec v) {
        const Vec c = v * F::splat(8193.0F);
        return c - (c - v);
    }
    static Vec load(const float* p) { return F::load(p); }
    static void store(float* p, Vec v) { F::store(p, v); }
    static Vec splat(float v) { return F::splat(cut(v)); }
    static Vec add(Vec a, Vec b) { return cut(a + b); }
    static Vec sub(Vec a, Vec b) { return cut(a - b); }
    static Vec mul(Vec a, Vec b) { return cut(a * b); }
    static Vec max(Vec a, Vec b) { return F::max(a, b); }
    static Vec fma(Vec sum, Vec a, Vec b) { return cut(sum + a * b); }
    static Vec fms(Vec sum, Vec a, Vec b) { return cut(sum - a * b); }
    template <int Lane>
    static Vec fmaLane(Vec sum, Vec a, Vec b) { return cut(sum + a * F::splat(b[Lane])); }
    template <int Lane>
    static Vec mulLane(Vec a, Vec b) { return cut(a * F::splat(b[Lane])); }
};

void require(bool ok, const char* what) {
    if (!ok) {
        std::fprintf(stderr, "FAILED: %s\n", what);
        std::exit(1);
    }
}

std::uint64_t state = 0x9E3779B97F4A7C15ULL;

double uniform() {
    state ^= state << 13;
    state ^= state >> 7;
    state ^= state << 17;
    return static_cast<double>(state >> 11) / 9007199254740992.0 * 2.0 - 1.0;
}

double bell() { return uniform() + uniform() + uniform(); }

struct Fixture {
    int channels;
    Samples weight;
    Samples bias;
    whale_g0::StageSpec spec{};

    explicit Fixture(int c) : channels(c) {
        const int taps[kBlocks] = {3, 7, 11};
        const int dilations[kUnits] = {1, 3, 5};
        std::size_t total = 0;
        for (const int k : taps) total += static_cast<std::size_t>(k * c * c) * 6;
        weight.resize(total);
        bias.resize(static_cast<std::size_t>(kConvs * c));
        for (float& b : bias) b = static_cast<float>(0.05 * bell());
        float* at = weight.data();
        spec.channels = c;
        for (int i = 0; i < kConvs; ++i) {
            const int k = taps[i / (2 * kUnits)];
            const int d = i % 2 == 0 ? dilations[i / 2 % kUnits] : 1;
            const double scale = 0.45 / std::sqrt(static_cast<double>(c * k));
            for (int n = 0; n < k * c * c; ++n) at[n] = static_cast<float>(scale * bell());
            spec.conv[i] = {k, d, at, bias.data() + i * c};
            at += k * c * c;
        }
    }

    /** 慢慢变的声音似的输入，各通道大小不一。 */
    Samples input(int positions) const {
        Samples x(static_cast<std::size_t>(channels * positions));
        for (int c = 0; c < channels; ++c) {
            const double size = 0.3 + 1.5 * std::fabs(uniform());
            double v = bell();
            for (int t = 0; t < positions; ++t) {
                v = 0.9 * v + 0.45 * bell();
                x[static_cast<std::size_t>(c * positions + t)] = static_cast<float>(size * v);
            }
        }
        return x;
    }
};

/** 照定义写的一遍，双精度，和内核没有一行共用。 */
Samples byDefinition(const Fixture& f, const Samples& x, int positions) {
    using Wide = std::vector<double>;
    const auto conv = [&](const Wide& in, const whale_g0::ConvSpec& s) {
        Wide out(in.size());
        const int pad = (s.taps - 1) / 2 * s.dilation;
        for (int o = 0; o < f.channels; ++o) {
            for (int t = 0; t < positions; ++t) {
                double sum = static_cast<double>(s.bias[o]);
                for (int i = 0; i < f.channels; ++i) {
                    for (int j = 0; j < s.taps; ++j) {
                        const int at = t - pad + j * s.dilation;
                        if (at >= 0 && at < positions) sum += static_cast<double>(s.weight[(o * f.channels + i) * s.taps + j]) * in[static_cast<std::size_t>(i * positions + at)];
                    }
                }
                out[static_cast<std::size_t>(o * positions + t)] = sum;
            }
        }
        return out;
    };
    const auto leaky = [](Wide v) {
        for (double& s : v) s = s < 0.0 ? s * static_cast<double>(0.1F) : s;
        return v;
    };
    Wide total(x.size(), 0.0);
    for (int block = 0; block < kBlocks; ++block) {
        Wide h(x.begin(), x.end());
        for (int unit = 0; unit < kUnits; ++unit) {
            const Wide y = conv(leaky(conv(leaky(h), f.spec.conv[(block * kUnits + unit) * 2])), f.spec.conv[(block * kUnits + unit) * 2 + 1]);
            for (std::size_t i = 0; i < h.size(); ++i) h[i] += y[i];
        }
        for (std::size_t i = 0; i < h.size(); ++i) total[i] += h[i];
    }
    Samples out(x.size());
    for (std::size_t i = 0; i < out.size(); ++i) out[i] = static_cast<float>(total[i] / 3.0);
    return out;
}

Samples byKernel(const Engine& engine, Method method, const Fixture& f, const Samples& x, int positions, int workers, int smalls, int budget, int rounds = 1) {
    whale_g0::Compiled* compiled = engine.compile(f.spec, method);
    require(compiled != nullptr && engine.bytes(compiled) > 0, "权重换得成");
    whale_g0::Work* work = engine.open(compiled, positions, workers, budget);
    require(work != nullptr, "开得了工");
    engine.load(work, x.data());
    const std::vector<int> cores(static_cast<std::size_t>(workers), -1);
    std::vector<long long> times(static_cast<std::size_t>(rounds), -1);
    whale_g0::runCrew(engine, work, cores.data(), workers, smalls, times.data(), rounds);
    for (const long long t : times) require(t >= 0, "每一遍都有用时");
    Samples out(x.size());
    engine.store(work, out.data());
    engine.close(work);
    engine.release(compiled);
    return out;
}

double snr(const Samples& want, const Samples& got) {
    double signal = 0.0, error = 0.0;
    for (std::size_t i = 0; i < want.size(); ++i) {
        const double w = static_cast<double>(want[i]);
        const double e = w - static_cast<double>(got[i]);
        signal += w * w;
        error += e * e;
    }
    return error == 0.0 ? 300.0 : 10.0 * std::log10(signal / error);
}

bool same(const Samples& a, const Samples& b) { return std::memcmp(a.data(), b.data(), a.size() * sizeof(float)) == 0; }

}  // namespace

int main() {
    const Engine& wide = whale_g0::floatEngine();
    const Engine half = g0::Doors<SoftHalfLanes>::engine();
    require(whale_g0::halfEngine() == nullptr && whale_g0::features() == 0, "电脑上没有半精度内核，也不谎报支持");

    // 两种算法都和定义一致，长短不一、比一块还短、除不尽的长度都算对。
    const Fixture small(16);
    double worst = 300.0;
    for (const int positions : {1, 2, 5, 21, 22, 23, 26, 64, 131}) {
        const Samples x = small.input(positions);
        const Samples want = byDefinition(small, x, positions);
        for (const Method method : {kDirect, kFast}) worst = std::fmin(worst, snr(want, byKernel(wide, method, small, x, positions, 1, 0, 256 << 10)));
    }
    require(worst > 110.0, "全精度下两种算法都和定义一致");

    // 怎么分活都不改变一个比特：线程数、大小核、一次处理多少。
    const Fixture middle(32);
    const int positions = 500;
    const Samples x = middle.input(positions);
    for (const Method method : {kDirect, kFast}) {
        const Samples alone = byKernel(wide, method, middle, x, positions, 1, 0, 256 << 10);
        require(same(alone, byKernel(wide, method, middle, x, positions, 2, 0, 256 << 10)), "两个线程");
        require(same(alone, byKernel(wide, method, middle, x, positions, 4, 2, 64 << 10, 3)), "两大两小，连算三遍");
        require(same(alone, byKernel(wide, method, middle, x, positions, 3, 3, 1)), "全是小核，每次最少");
        require(same(alone, byKernel(wide, method, middle, x, positions, 1, 0, 8 << 20)), "一次全处理");
    }

    // 半精度：这里只守着「没有算坏」和「快速卷积不比逐点算差」；过不过 50 dB 那条线由手机上的真实权重说了算。
    const Samples want = byKernel(wide, kDirect, middle, x, positions, 2, 0, 256 << 10);
    const double direct = snr(want, byKernel(half, kDirect, middle, x, positions, 2, 0, 256 << 10));
    const double fast = snr(want, byKernel(half, kFast, middle, x, positions, 2, 0, 256 << 10));
    std::printf("full precision worst %.1f dB, half direct %.1f dB, half fast %.1f dB\n", worst, direct, fast);
    require(fast > 45.0 && direct > 45.0, "模拟半精度的信噪比");
    require(fast > direct - 3.0, "快速卷积不比逐点算差");
    std::printf("g0 selftest ok\n");
    return 0;
}
