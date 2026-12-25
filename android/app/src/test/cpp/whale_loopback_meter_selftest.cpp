/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
// T-142 主机自测（只在单测里编译，不进 APK）：直接跑出货的回环定位，由 AddressSanitizer / UBSan / LeakSanitizer 盯着。
// 提示音放在带小数的已知位置，过一遍造出来的房间，再看找回来的位置差多少；没有提示音的录音一律不许说听到了。
#include "whale_loopback_meter.hpp"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <limits>
#include <vector>

namespace {

namespace wl = whale_loopback;

constexpr int kRecording = 76'800;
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

double gauss() { return std::sqrt(-2.0 * std::log(unit() + 1e-12)) * std::cos(2.0 * kPi * unit()); }

struct Echo {
    double afterMs;
    double gain;
};

/** 提示音晚 [delay] 个采样（带小数）到，再叠上几次反射与白噪声。 */
std::vector<float> room(const std::vector<float>& tone, double delay, double gain, const std::vector<Echo>& echoes, double noise) {
    std::vector<double> sum(kRecording, 0.0);
    const auto add = [&](double at, double g) {
        const int whole = static_cast<int>(std::floor(at));
        const double part = at - whole;
        double taps[33];
        for (int k = -16; k <= 16; ++k) {
            const double x = k - part;
            const double sinc = std::abs(x) < 1e-9 ? 1.0 : std::sin(kPi * x) / (kPi * x);
            taps[k + 16] = sinc * (0.5 + 0.5 * std::cos(kPi * x / 17.0));
        }
        for (int i = 0; i < wl::kToneSamples; ++i) {
            const double v = g * static_cast<double>(tone[static_cast<std::size_t>(i)]);
            if (v == 0.0) continue;
            for (int k = -16; k <= 16; ++k) {
                const int to = whole + i + k;
                if (to >= 0 && to < kRecording) sum[static_cast<std::size_t>(to)] += v * taps[k + 16];
            }
        }
    };
    add(delay, gain);
    for (const Echo& e : echoes) add(delay + e.afterMs * 48.0, gain * e.gain);
    std::vector<float> out(kRecording);
    for (std::size_t i = 0; i < out.size(); ++i) out[i] = static_cast<float>(sum[i] + noise * gauss());
    return out;
}

wl::Heard listen(const std::vector<float>& recording, std::vector<float>& scratch) {
    wl::Heard heard;
    const int n = static_cast<int>(recording.size());
    require(wl::load(recording.data(), n, scratch.data()), "the recording is accepted");
    require(wl::search(scratch.data(), n, heard), "the search runs");
    return heard;
}

bool clear(const wl::Heard& h) { return h.likeness >= 0.2F && h.lead >= 2.5F && h.spread <= 48; }

}  // namespace

int main() {
    std::vector<float> tone(wl::kToneSamples, 9.0F);
    std::vector<float> scratch(wl::kScratch);
    require(wl::tone(tone.data(), wl::kToneSamples, 0.6F), "the tone is written");
    float peak = 0.0F;
    for (int i = 0; i < wl::kToneSamples; ++i) {
        const float v = tone[static_cast<std::size_t>(i)];
        peak = std::max(peak, std::abs(v));
        bool inside = false;
        for (const int start : wl::kStarts) inside = inside || (i >= start && i < start + wl::kNote);
        if (!inside) require(v == 0.0F, "silence between the notes");
    }
    require(peak > 0.59F && peak <= 0.6F, "the peak is the level asked for");
    require(std::abs(tone[0]) < 1e-4F && std::abs(tone[static_cast<std::size_t>(wl::kNote - 1)]) < 1e-4F, "no click at either end");
    require(!wl::tone(tone.data(), 100, 0.6F) && !wl::tone(tone.data(), wl::kToneSamples, 0.0F) &&
                !wl::tone(tone.data(), wl::kToneSamples, std::numeric_limits<float>::quiet_NaN()) && !wl::tone(nullptr, wl::kToneSamples, 0.5F),
            "bad arguments write nothing");

    struct Scene {
        const char* name;
        double gain;
        std::vector<Echo> echoes;
        double noise;
    };
    const std::vector<Scene> scenes = {
        {"clean", 0.2, {}, 0.0},
        {"table echo louder than the direct sound", 0.2, {{1.2, 1.3}, {4.0, 0.6}}, 0.0005},
        {"small room", 0.2, {{3.0, 0.7}, {7.0, 0.5}, {13.0, 0.4}, {21.0, 0.3}}, 0.002},
        {"very quiet", 0.004, {}, 0.0008},
        {"noise 10 dB above the tone", 0.02, {}, 0.027},
    };
    seed(142);
    for (const Scene& scene : scenes) {
        double worst = 0.0;
        float leastLike = 1.0F, leastLead = 999.0F;
        int mostSpread = 0;
        for (int round = 0; round < 6; ++round) {
            const double delay = 1'000.0 + unit() * 40'000.0;
            const wl::Heard h = listen(room(tone, delay, scene.gain, scene.echoes, scene.noise), scratch);
            require(clear(h), scene.name);
            worst = std::max(worst, std::abs(static_cast<double>(h.at) - delay) / 48.0);
            leastLike = std::min(leastLike, h.likeness);
            leastLead = std::min(leastLead, h.lead);
            mostSpread = std::max(mostSpread, h.spread);
        }
        std::printf("%s: off by at most %.4f ms, likeness %.2f, lead %.1f, notes %d samples apart\n", scene.name, worst,
                    static_cast<double>(leastLike), static_cast<double>(leastLead), mostSpread);
        require(worst < 0.1, "a tenth of a millisecond");
    }

    // 没有提示音：噪声、哼唱、连着的扫频、静音、只有一声。
    float mostLike = 0.0F;
    for (int round = 0; round < 24; ++round) {
        std::vector<float> x(kRecording, 0.0F);
        double phase = 0.0, pitch = 120.0 + 40.0 * (round % 6);
        for (int i = 0; i < kRecording; ++i) {
            const double t = static_cast<double>(i) / 48'000.0;
            double v = 0.0;
            if (round % 4 == 0) v = 0.2 * gauss();
            if (round % 4 == 1) {
                pitch += 0.002 * gauss();
                phase += 2.0 * kPi * pitch / 48'000.0;
                for (int k = 1; k < 30; ++k) v += 0.1 / k * std::sin(k * phase);
                v *= 0.5 + 0.5 * std::sin(2.0 * kPi * 3.0 * t);
            }
            if (round % 4 == 2) {
                const double at = std::fmod(t, 0.13 + 0.01 * round);
                v = 0.2 * std::sin(2.0 * kPi * (1'500.0 * at + 20'000.0 * at * at));
            }
            if (round % 4 == 3) v = 0.3 * (std::fmod(t, 0.25) < 0.004 ? gauss() : 0.0);
            x[static_cast<std::size_t>(i)] = static_cast<float>(v);
        }
        const wl::Heard h = listen(x, scratch);
        require(!clear(h), "nothing was played");
        mostLike = std::max(mostLike, h.likeness);
    }
    std::printf("nothing played, 24 recordings: likeness at most %.3f\n", static_cast<double>(mostLike));
    require(mostLike < 0.12F, "far below the bar");
    require(!clear(listen(std::vector<float>(kRecording, 0.0F), scratch)), "digital silence");
    std::vector<float> alone(kRecording, 0.0F);
    std::copy(tone.begin(), tone.begin() + wl::kNote, alone.begin() + 20'000);
    require(!clear(listen(alone, scratch)), "one note of three is not the tone");
    std::vector<float> cut(kRecording, 0.0F);
    std::copy(tone.begin(), tone.begin() + 15'000, cut.end() - 15'000);
    require(!clear(listen(cut, scratch)), "a tone that is cut off is not measured");

    // 边界：最短、最长、紧贴开头和结尾。
    std::vector<float> tight(static_cast<std::size_t>(wl::kToneSamples + wl::kNote), 0.0F);
    std::copy(tone.begin(), tone.end(), tight.begin());
    require(std::abs(listen(tight, scratch).at) < 0.5F, "at the very start");
    std::vector<float> longest(static_cast<std::size_t>(wl::kMaxRecording), 0.0F);
    std::copy(tone.begin(), tone.end(), longest.end() - wl::kToneSamples);
    require(std::abs(listen(longest, scratch).at - static_cast<float>(wl::kMaxRecording - wl::kToneSamples)) < 0.5F, "at the very end");

    wl::Heard untouched;
    require(!wl::load(tight.data(), static_cast<int>(tight.size()) - 1, scratch.data()), "too short");
    require(!wl::load(longest.data(), wl::kMaxRecording + 1, scratch.data()), "too long");
    require(!wl::load(nullptr, kRecording, scratch.data()) && !wl::load(tight.data(), static_cast<int>(tight.size()), nullptr), "no buffers");
    require(!wl::search(scratch.data(), 10, untouched) && !wl::search(nullptr, kRecording, untouched) && untouched.likeness == 0.0F, "refused");
    tight[77] = std::numeric_limits<float>::infinity();
    require(!wl::load(tight.data(), static_cast<int>(tight.size()), scratch.data()), "a broken sample is refused");
    std::printf("loopback meter selftest OK, %d checks\n", checks);
    return 0;
}
