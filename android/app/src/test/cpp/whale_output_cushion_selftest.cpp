/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
// T-141 主机自测（只在单测里编译，不进 APK）：直接跑出货的抖动缓冲，由 AddressSanitizer / UBSan / LeakSanitizer 盯着。
// 写的一方按带抖动、卡顿和钟差的时间线送块，回调按声卡的节奏取，与「写多少播多少」的老办法对照。
#include "whale_output_cushion.hpp"

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <thread>
#include <utility>
#include <vector>

namespace {

namespace wo = whale::output;

constexpr int kRate = 48000;
constexpr int kBlock = 960;
constexpr double kPi = 3.14159265358979323846;

int checks = 0;

void require(bool ok, const char* what) {
    ++checks;
    if (!ok) {
        std::fprintf(stderr, "FAILED: %s\n", what);
        std::exit(1);
    }
}

std::uint64_t state = 1;

void seed(std::uint64_t n) { state = n * 0x9E3779B97F4A7C15ULL; }

double unit() {
    state ^= state << 13;
    state ^= state >> 7;
    state ^= state << 17;
    return static_cast<double>(state >> 40) / 16777216.0;
}

/** 8 秒一循环：五句「话」，每句 1.2 秒，中间停 0.4 秒，停的时候只有很轻的底噪。 */
std::vector<float> makeVoice() {
    seed(77);
    const double pitch[5] = {110, 140, 180, 220, 160};
    std::vector<float> x(static_cast<std::size_t>(kRate) * 8);
    for (std::size_t i = 0; i < x.size(); ++i) {
        const double t = static_cast<double>(i) / kRate;
        const int phrase = static_cast<int>(t / 1.6);
        const double at = t - phrase * 1.6;
        const double env = at >= 1.2 ? 0.0 : std::min({1.0, at / 0.02, (1.2 - at) / 0.02});
        const double w = 2 * kPi * pitch[phrase] * at;
        const double voice = 0.25 * (std::sin(w) + 0.5 * std::sin(2 * w) + 0.3 * std::sin(3 * w));
        x[i] = static_cast<float>(env * voice + 0.0004 * (2 * unit() - 1));
    }
    return x;
}

struct Weather {
    const char* name;
    double sigma;      // 平时每拍晚多少（秒，标准差）
    double perSecond;  // 每秒卡几次
    double stall;      // 一次最多卡多久（秒）
};

/** 每一块真正写入的时刻。软件时钟落后不到 60 ms 会追回来，再多就从现在重新数——与播放线程一致。 */
std::vector<double> makeWrites(double seconds, const Weather& w, double ppm) {
    std::vector<double> at;
    double next = 0;
    double now = 0;
    while (now < seconds) {
        const double a = unit();
        const double b = unit();
        double wake = next + w.sigma * std::fabs(std::sqrt(-2 * std::log(1 - a)) * std::cos(2 * kPi * b));
        if (w.perSecond > 0) {
            const double hit = unit();
            const double size = unit();
            if (hit < w.perSecond * 0.02) wake += (0.3 + 0.7 * size) * w.stall;
        }
        now = std::max(now, wake);
        at.push_back(now * (1 + ppm * 1e-6));
        next += 0.02;
        if (now - next > 0.06) next = now + 0.02;
    }
    return at;
}

struct Scene {
    double seconds = 60;
    int burst = 96;
    double gapAt = -1;    // 这时候输出流被收走
    double gapFor = 0;    // 过这么久换好新的
    double hushFrom = -1; // 静音 / 不写
    double hushTo = -1;
    bool muted = false;   // 上面那段是静音（回调知道）还是写的一方停了（回调不知道）
};

struct Outcome {
    int breaks = 0;      // 断声
    int hardCuts = 0;    // 从响的地方一步到 0，或反过来
    int refused = 0;     // 写不进
    double meanMs = 0;   // 缓冲里平均压着多少
    double endMs = 0;    // 最后几秒
    double mostMs = 0;
    int cutMs = 0;
    int addedMs = 0;
};

Outcome play(const std::vector<float>& voice, const std::vector<double>& writes, const Scene& s, bool plain) {
    wo::SpscPcmRing ring(1);
    wo::OutputCushion cushion(kRate, 1);
    std::vector<float> block(kBlock);
    std::vector<float> out(static_cast<std::size_t>(s.burst));
    Outcome r;
    std::size_t w = 0;
    std::size_t source = 0;
    double t = 0;
    bool gapDone = s.gapAt < 0;
    bool dry = true;
    bool begun = false;
    float last = 0;
    double sum = 0;
    double endSum = 0;
    long counted = 0;
    long endCounted = 0;
    const auto deliver = [&](bool replacing) {
        while (w < writes.size() && writes[w] <= t) {
            const double when = writes[w++];
            if (when >= s.hushFrom && when < s.hushTo) continue;
            if (replacing) continue;
            for (float& v : block) {
                v = voice[source];
                source = source + 1 == voice.size() ? 0 : source + 1;
            }
            if (ring.write(block.data(), block.size()) != block.size()) ++r.refused;
        }
    };
    while (t < s.seconds) {
        if (!gapDone && t >= s.gapAt) {
            gapDone = true;
            t += s.gapFor;
            deliver(true);
            cushion.restart();
        }
        deliver(false);
        if (plain) {
            const std::size_t got = ring.read(out.data(), out.size());
            std::fill(out.begin() + static_cast<std::ptrdiff_t>(got), out.end(), 0.0F);
            if (got > 0) begun = true;
            if (got < out.size() && begun && !dry) ++r.breaks;
            dry = got < out.size();
        } else {
            cushion.render(ring, out.data(), out.size(), s.muted && t >= s.hushFrom && t < s.hushTo);
        }
        for (const float v : out) {
            if ((v == 0.0F) != (last == 0.0F) && std::fabs(v - last) > 0.02F) ++r.hardCuts;
            last = v;
        }
        const double ms = static_cast<double>(ring.writtenTo() - ring.readTo()) * 1000.0 / kRate;
        r.mostMs = std::max(r.mostMs, ms);
        if (t > s.seconds / 5) {
            sum += ms;
            ++counted;
        }
        if (t > s.seconds - 5) {
            endSum += ms;
            ++endCounted;
        }
        t += static_cast<double>(s.burst) / kRate;
    }
    r.meanMs = sum / static_cast<double>(counted);
    r.endMs = endSum / static_cast<double>(endCounted);
    if (!plain) {
        const wo::OutputCushion::Stats stats = cushion.stats();
        r.breaks = stats.dryRuns;
        r.cutMs = stats.cutFrames * 1000 / kRate;
        r.addedMs = stats.addedFrames * 1000 / kRate;
    }
    return r;
}

/** 三种环境，新老对照：断得更少、没有硬切口、平稳时不多压延迟。 */
void compare(const std::vector<float>& voice) {
    const Weather all[3] = {
        {"calm", 0.0008, 0, 0},
        {"background", 0.004, 0.125, 0.035},
        {"squeezed", 0.006, 0.4, 0.070},
    };
    for (int k = 0; k < 3; ++k) {
        Outcome sum[2];
        for (std::uint64_t turn = 1; turn <= 3; ++turn) {
            seed(turn * 10 + static_cast<std::uint64_t>(k));
            Scene s;
            s.seconds = 240;
            const std::vector<double> writes = makeWrites(s.seconds, all[k], 0);
            for (int plain = 0; plain < 2; ++plain) {
                const Outcome r = play(voice, writes, s, plain == 1);
                sum[plain].breaks += r.breaks;
                sum[plain].hardCuts += r.hardCuts;
                sum[plain].meanMs += r.meanMs / 3;
                sum[plain].refused += r.refused;
            }
        }
        std::printf("BENCH %s: before %d breaks / %d hard cuts / %.1f ms, now %d breaks / %d hard cuts / %.1f ms (12 min)\n",
                    all[k].name, sum[1].breaks, sum[1].hardCuts, sum[1].meanMs,
                    sum[0].breaks, sum[0].hardCuts, sum[0].meanMs);
        require(sum[0].hardCuts == 0, "no hard cuts with the cushion");
        require(sum[0].refused == 0, "the ring never fills up");
        if (k == 0) {
            require(sum[0].breaks == 0, "a calm writer never breaks up");
            require(sum[0].meanMs < 22, "a calm writer costs little latency");
        } else {
            require(sum[1].breaks > 0, "the old way does break up here");
            require(3 * sum[0].breaks < 2 * sum[1].breaks, "clearly fewer breaks");
        }
    }
}

void special(const std::vector<float>& voice) {
    const Weather calm = {"calm", 0.0008, 0, 0};
    const auto run = [&](const char* name, const Scene& s, double ppm, double atMostMs = 30) {
        seed(5);
        const Outcome r = play(voice, makeWrites(s.seconds, calm, ppm), s, false);
        std::printf("SCENE %s: %d breaks, %d hard cuts, mean %.1f ms, end %.1f ms, most %.0f ms, cut %d ms, added %d ms\n",
                    name, r.breaks, r.hardCuts, r.meanMs, r.endMs, r.mostMs, r.cutMs, r.addedMs);
        require(r.refused == 0, "nothing refused");
        require(r.endMs < atMostMs, "latency comes back down");
        return r;
    };
    Scene s;
    s.gapAt = 30;
    s.gapFor = 0.15;
    // 流被收走的那一刻我们管不了（系统直接不取了），所以这里最多留一个切口；换好以后必须是淡入。
    require(run("stream replaced", s, 0).hardCuts <= 1, "a replaced stream fades back in");
    s = Scene();
    s.hushFrom = 20;
    s.hushTo = 40;
    s.muted = true;
    const Outcome muted = run("muted 20 s", s, 0);
    require(muted.breaks == 0 && muted.hardCuts == 0, "muting fades and is not a break");
    s.muted = false;
    const Outcome paused = run("writer pauses 20 s", s, 0);
    require(paused.breaks == 1 && paused.hardCuts == 0, "a pause is one faded break");
    s = Scene();
    s.seconds = 1200;
    s.burst = 192;
    for (const double ppm : {-300.0, -100.0, 100.0, 300.0}) {
        char name[32];
        std::snprintf(name, sizeof name, "clock %+.0f ppm, 20 min", ppm);
        // 量早晚用的是一分钟的窗口，钟差每分钟漂多少（300 ppm 是 18 ms）就得多留多少；要紧的是 20 分钟后没有越攒越多。
        const Outcome r = run(name, s, ppm, 30 + std::fabs(ppm) * 60 / 1000);
        require(r.hardCuts == 0 && r.breaks <= 1, "clock drift is absorbed in the pauses");
    }
    s = Scene();
    s.seconds = 30;
    for (const int burst : {1, 48, 96, 192, 441, 960, 1920, 4096}) {
        s.burst = burst;
        char name[32];
        std::snprintf(name, sizeof name, "%d frames per callback", burst);
        const Outcome r = run(name, s, 0);
        require(r.hardCuts == 0, "every callback size works");
        if (burst <= kBlock) require(r.breaks == 0, "ordinary callback sizes never break up");
    }
}

/** 响着的时候一个采样都不能丢、不能重：每个值都写着自己的序号。两个线程真的同时跑。 */
void nothingIsLostWhileLoud() {
    wo::SpscPcmRing ring(2);
    wo::OutputCushion cushion(kRate, 2);
    std::atomic<bool> stop{false};
    std::thread writer([&] {
        std::vector<float> block(static_cast<std::size_t>(kBlock) * 2);
        std::uint32_t n = 0;
        while (!stop.load()) {
            if (ring.writtenTo() - ring.readTo() > 3 * kBlock) {
                std::this_thread::yield();
                continue;
            }
            for (std::size_t i = 0; i < static_cast<std::size_t>(kBlock); ++i, ++n) {
                block[2 * i] = static_cast<float>(4096 + n % 4096) / 16384.0F;
                block[2 * i + 1] = -block[2 * i];
            }
            if (ring.write(block.data(), static_cast<std::size_t>(kBlock)) != static_cast<std::size_t>(kBlock)) std::abort();
        }
    });
    long followed = 0;
    long jumps = 0;
    int before = -1;
    for (int turn = 0; turn < 20000; ++turn) {
        std::vector<float> out(static_cast<std::size_t>(1 + turn % 300) * 2);
        cushion.render(ring, out.data(), out.size() / 2, false);
        for (std::size_t i = 0; i < out.size(); i += 2) {
            require(out[i] == -out[i + 1], "both channels move together");
            const float number = out[i] * 16384.0F - 4096.0F;
            const bool full = number >= 0 && number == std::floor(number);
            const int index = full ? static_cast<int>(number) : -1;
            if (full && before >= 0) {
                if (index == (before + 1) % 4096) ++followed; else ++jumps;
            }
            before = index;
        }
        if (turn % 7 == 0) std::this_thread::yield();
    }
    stop.store(true);
    writer.join();
    std::printf("SCENE two threads: %ld samples in order, %ld jumps, %d breaks\n", followed, jumps, cushion.stats().dryRuns);
    require(followed > 1000, "sound came through");
    require(jumps <= 2L * (cushion.stats().dryRuns + 1), "samples only go missing around a break");
}

}  // namespace

int main() {
    const std::vector<float> voice = makeVoice();
    compare(voice);
    special(voice);
    nothingIsLostWhileLoud();
    std::printf("output cushion selftest OK, %d checks\n", checks);
    return 0;
}
