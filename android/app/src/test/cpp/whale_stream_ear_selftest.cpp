/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * T-227 流式耳朵运行时的自测，配一份假的 ONNX Runtime，在 CI 主机上跑。
 *   不带参数   核对、换手、清零、拒收、逐个调用失败，由 AddressSanitizer / UBSan / LeakSanitizer 盯着；
 *   race       两只耳朵各在一条线程上同时算，再换线程接着算、换线程关，由 ThreadSanitizer 盯着；
 *   alloc      打开以后再算 200 步，一次内存都不许分配；
 *   bench      除去模型本身，这一层每步要多久。
 */
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <limits>
#include <memory>
#include <string>
#include <thread>
#include <vector>

#include "mock_onnxruntime.hpp"
#include "whale_stream_ear.hpp"

using whale_ear::Outcome;
using whale_ear::StreamEar;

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

int failures = 0;
int checks = 0;

void require(bool good, const std::string& what) {
    ++checks;
    if (!good) {
        ++failures;
        std::printf("不对：%s\n", what.c_str());
    }
}

/** 和真模型一个路数：一段声音，12 层 K / V，卷积和位置缓存，外加一个数步数的整数。输出的先后故意和输入不一样。 */
std::string healthy(int layers = 12, int rows = 50) {
    std::string in = "in audio float 1,4880\nin conv_cache float 1,640\nin pos_cache float 1,768,19\nin past_len int64 1\n";
    std::string out = "out feat float 1,15,768\n";
    for (int i = layers - 1; i >= 0; --i) {
        const std::string n = std::to_string(i);
        out += "out v_" + n + "_out float 1,12," + std::to_string(rows) + ",64 v_" + n + "_in\n";
    }
    for (int i = 0; i < layers; ++i) {
        const std::string n = std::to_string(i);
        in += "in k_" + n + "_in float 1,12," + std::to_string(rows) + ",64\nin v_" + n + "_in float 1,12," + std::to_string(rows) + ",64\n";
        out += "out k_" + n + "_out float 1,12," + std::to_string(rows) + ",64 k_" + n + "_in\n";
    }
    return in + out + "out new_pos_cache float 1,768,19 pos_cache\nout new_conv_cache float 1,640 conv_cache\nout present_len int64 1 past_len\n";
}

struct Model {
    std::string path;
    explicit Model(const std::string& text) {
        static std::atomic<int> count{0};
        path = "ear-model-" + std::to_string(++count) + ".txt";
        std::ofstream(path) << text;
    }
    ~Model() { std::remove(path.c_str()); }
    Model(const Model&) = delete;
    Model& operator=(const Model&) = delete;
};

std::unique_ptr<StreamEar> openOr(const Model& model, std::string& why) { return StreamEar::open(OrtGetApiBase(), model.path.c_str(), 2, why); }

void speak(float* audio, int step, int seed = 0) {
    for (int i = 0; i < whale_ear::kAudio; ++i) audio[i] = static_cast<float>(0.3 * std::sin(0.013 * static_cast<double>(i + step * whale_ear::kHop + seed * 977)));
}

std::vector<float> stepOf(StreamEar& ear, int step, Outcome want = Outcome::Ok) {
    speak(ear.audio(), step);
    const Outcome got = ear.step();
    require(got == want, "第 " + std::to_string(step) + " 步的结果是 " + std::to_string(static_cast<int>(got)));
    return std::vector<float>(ear.features(), ear.features() + whale_ear::kFeatures);
}

bool sameBits(const std::vector<float>& a, const std::vector<float>& b) { return a.size() == b.size() && std::memcmp(a.data(), b.data(), a.size() * sizeof(float)) == 0; }

/** 换手、清零以后和冷启动逐位一样；奇数步、偶数步停下来都一样。 */
void walksAndResets() {
    const Model model(healthy());
    std::string why;
    const auto ear = openOr(model, why);
    require(ear != nullptr, "打不开：" + why);
    if (ear == nullptr) return;
    require(ear->states() == 27, "状态应有 27 对");
    require(!ear->reset(), "刚打开就是干净的");
    std::vector<std::vector<float>> cold;
    for (int i = 0; i < 25; ++i) cold.push_back(stepOf(*ear, i));
    require(!sameBits(cold[0], cold[1]), "记忆没起作用");

    // 照递推的定义另算一遍，不经过这一层的双缓冲。
    struct Memory { double first, last; std::size_t firstAt, lastAt; };
    std::vector<Memory> states;
    std::vector<std::size_t> sizes{640, 768 * 19, 1};
    for (int i = 0; i < 24; ++i) sizes.push_back(12 * 50 * 64);
    for (const std::size_t n : sizes) states.push_back({0.0, 0.0, 0, n - 1});
    std::vector<float> wave(whale_ear::kAudio);
    double worst = 0.0;
    for (int t = 0; t < 25; ++t) {
        speak(wave.data(), t);
        double memory = 0.0;
        for (std::size_t s = 0; s < states.size(); ++s) memory += static_cast<double>(s + 2) * (states[s].first + states[s].last);
        for (std::size_t i = 0; i < static_cast<std::size_t>(whale_ear::kFeatures); i += 37) {
            const std::size_t row = i / 768;
            const std::size_t column = i % 768;
            const double want = static_cast<double>(wave[row * 320 + column % 400]) + 0.001 * memory + 0.0001 * static_cast<double>(column);
            worst = std::max(worst, std::fabs(want - static_cast<double>(cold[static_cast<std::size_t>(t)][i])));
        }
        for (std::size_t s = 0; s < states.size(); ++s) {
            const auto next = [&](double old, std::size_t at) {
                if (s == 2) return old + 15.0;
                return 0.5 * old + 0.25 * static_cast<double>(wave[(at * 7 + s + 1) % 4800]) + 0.01 * static_cast<double>(s + 2);
            };
            states[s].first = next(states[s].first, states[s].firstAt);
            states[s].last = next(states[s].last, states[s].lastAt);
        }
    }
    require(worst < 1e-5, "和照定义算的差了 " + std::to_string(worst));

    for (const int stop : {1, 2, 7, 10}) {
        ear->reset();
        for (int i = 0; i < stop; ++i) stepOf(*ear, i + 40);
        require(ear->reset(), "用过就要清");
        require(!ear->reset(), "清过不再清");
        for (int i = 0; i < 12; ++i) require(sameBits(stepOf(*ear, i), cold[static_cast<std::size_t>(i)]), "清零以后第 " + std::to_string(i) + " 步和冷启动不一样");
    }
    require(ear->runUs() >= 0 && ear->checkUs() >= 0, "用时");
}

/** 坏了一步：报出来，状态清掉，下一步等于冷启动。 */
void badStepsNeverLeaveDirtyState() {
    const std::vector<std::pair<std::string, Outcome>> faults{{"nan 4\n", Outcome::NotFinite}, {"rot 4\n", Outcome::NotFinite}, {"err 4\n", Outcome::Failed}};
    for (const auto& [line, want] : faults) {
        const Model model(healthy(2) + line);
        std::string why;
        const auto ear = openOr(model, why);
        require(ear != nullptr, why);
        if (ear == nullptr) continue;
        const auto first = stepOf(*ear, 0);
        const auto second = stepOf(*ear, 1);
        stepOf(*ear, 2);
        stepOf(*ear, 3, want);
        require(!ear->reset(), line + "出错以后已经是干净的");
        require(sameBits(stepOf(*ear, 0), first), line + "出错以后等于从头开始");
        require(sameBits(stepOf(*ear, 1), second), line + "接着也对");
    }
    const float good[3] = {0.0f, -std::numeric_limits<float>::max(), std::numeric_limits<float>::denorm_min()};
    require(whale_ear::allFinite(good, 3), "正常的数");
    for (const float bad : {std::numeric_limits<float>::quiet_NaN(), -std::numeric_limits<float>::quiet_NaN(), std::numeric_limits<float>::infinity(), -std::numeric_limits<float>::infinity()}) {
        std::vector<float> many(1000, 1.0f);
        many[997] = bad;
        require(!whale_ear::allFinite(many.data(), many.size()), "坏数要认出来");
    }
}

void refusesWhatItCannotRun() {
    const std::string audio = "in audio float 1,4880\n";
    const std::string feat = "out feat float 1,15,768\n";
    const std::string kv = "in k_0 float 1,8\nout new_k_0 float 1,8 k_0\n";
    const std::vector<std::pair<std::string, std::string>> bad{
        {"in audio float 1,4800\n" + feat + kv, "[1,4880]"},
        {"in audio float 1,-1\n" + feat + kv, "长度不固定"},
        {"in audio int64 1,4880\n" + feat + kv, "[1,4880]"},
        {audio + "in more float 1,4880\n" + feat + kv, "[1,4880]"},
        {audio + "out feat float 1,14,768\n" + kv, "[1,15,768]"},
        {audio + "out feat float 1,15,256\n" + kv, "[1,15,768]"},
        {audio + "out feat float 1,15,768,1\n" + kv, "[1,15,768]"},
        {audio + feat, "不是流式模型"},
        {audio + feat + "in k_0 float 1,8\n", "只进不出"},
        {audio + feat + kv + "out new_v_0 float 1,8 k_0\n", "没有对应的输入"},
        {audio + feat + "in k_0 float 1,8\nout new_k_0 float 1,9 k_0\n", "进出不一样"},
        {audio + feat + "in k_0 float 1,8\nout new_k_0 int64 1,8 k_0\n", "进出不一样"},
        {audio + feat + "in k_0 float 1,-1,8\nout new_k_0 float 1,-1,8 k_0\n", "长度不固定"},
        {audio + feat + "in k_0 float 1,0\nout new_k_0 float 1,0 k_0\n", "长度不固定"},
        {audio + feat + "in k_0 float 1,8\nout new_k_0 float 1,8 k_0\nout k_0_out float 1,8 k_0\n", "不止一个"},
        {audio + feat + "in k_0 float 1,8\nin past_k_0 float 1,8\nout new_k_0 float 1,8 k_0\n", "不止一个"},
        {audio + feat + "in k_0 half 1,8\nout new_k_0 half 1,8 k_0\n", "不认得的类型"},
        {audio + feat + "in k_0 float 9000000000,9000000000,9000000000\nout new_k_0 float 9000000000,9000000000,9000000000 k_0\n", "太大"},
        {audio + feat + "in k_0 float 9000000\nin v_0 float 9000000\nout new_k_0 float 9000000 k_0\nout new_v_0 float 9000000 v_0\n", "太大"},
        {audio + feat + "in k_0 float 1,1,1,1,1,1,1,1,8\nout new_k_0 float 1,1,1,1,1,1,1,1,8 k_0\n", "9 维"},
        {"这不是模型\n", "模型打不开"},
    };
    const long before = mockAlive();
    for (const auto& [text, expected] : bad) {
        const Model model(text);
        std::string why;
        const auto ear = openOr(model, why);
        require(ear == nullptr, "这份不该打得开：" + text);
        require(why.find(expected) != std::string::npos, "原因应提到「" + expected + "」，实际是「" + why + "」");
        require(mockAlive() == before, "拒收以后还有东西没放掉：" + why);
    }
    std::string why;
    require(StreamEar::open(nullptr, "x", 2, why) == nullptr && !why.empty(), "没有库");
    const whale_ort::Base old{[](std::uint32_t) -> const void* { return nullptr; }, OrtGetApiBase()->getVersionString};
    require(StreamEar::open(&old, "x", 2, why) == nullptr && why.find("不是这一版") != std::string::npos, "库太旧");
    require(StreamEar::open(OrtGetApiBase(), "no-such-model", 2, why) == nullptr && why.find("没有这个文件") != std::string::npos, "没有文件：" + why);

    const std::vector<std::pair<std::string, std::string>> names{{"k_0_in", "k_0_out"}, {"past_key_values.3.key", "present.3.key"}, {"conv_cache", "new_conv_cache"},
                                  {"cache_v7", "next_v7"}, {"Pos-Cache", "pos_cache_updated"}, {"state_12", "state_12_out"}, {"past_key_values.3.value", "present_v_3"}};
    for (const auto& [in, out] : names) {
        const bool pairs = whale_ear::stateKey(in) == whale_ear::stateKey(out);
        require(pairs == (out != "present_v_3"), in + " ↔ " + out);
    }
    require(whale_ear::stateKey("k_1") != whale_ear::stateKey("k_11") && whale_ear::stateKey("k_1") != whale_ear::stateKey("v_1"), "不同的状态不能混");
}

/** 打开的每一步都可能失败：让第 1、2、3……次调用依次报错，哪一次都得干净地退回来。 */
void everyCallMayFail() {
    const Model model(healthy(2));
    const long before = mockAlive();
    long at = 1;
    for (; at < 5000; ++at) {
        mockFailAt(at);
        std::string why;
        const auto ear = openOr(model, why);
        if (ear != nullptr) break;
        require(why.find("故意失败") != std::string::npos, "第 " + std::to_string(at) + " 次：" + why);
        require(mockAlive() == before, "第 " + std::to_string(at) + " 次失败以后有东西没放掉");
    }
    require(at > 60, "应该数到了很多次调用，只有 " + std::to_string(at));
    require(mockAlive() == before, "关掉以后有东西没放掉");
    mockFailAt(0);
    std::printf("open survives a failure at each of %ld calls\n", at - 1);
}

int race() {
    const Model model(healthy(3));
    std::vector<std::vector<float>> want;
    std::string why;
    {
        const auto ear = openOr(model, why);
        if (ear == nullptr) return 1;
        for (int i = 0; i < 24; ++i) want.push_back(stepOf(*ear, i));
    }
    std::unique_ptr<StreamEar> ears[2];
    std::atomic<int> wrong{0};
    const auto walk = [&](int which, int from) {
        for (int i = from; i < from + 12; ++i) {
            speak(ears[which]->audio(), i);
            if (ears[which]->step() != Outcome::Ok || std::memcmp(ears[which]->features(), want[static_cast<std::size_t>(i)].data(), sizeof(float) * whale_ear::kFeatures) != 0) ++wrong;
        }
    };
    const auto both = [](auto first, auto second) {
        std::thread a(first);
        std::thread b(second);
        a.join();
        b.join();
    };
    std::string whys[2];
    both([&] { ears[0] = openOr(model, whys[0]); }, [&] { ears[1] = openOr(model, whys[1]); });
    if (ears[0] == nullptr || ears[1] == nullptr) return 1;
    both([&] { walk(0, 0); }, [&] { walk(1, 0); });
    both([&] { walk(1, 12); }, [&] { walk(0, 12); });
    both([&] { ears[0].reset(); }, [&] { ears[1].reset(); });
    if (wrong != 0 || failures != 0 || mockAlive() != 0) return 1;
    std::printf("ear race OK\n");
    return 0;
}

int bench() {
    const Model model(healthy());
    std::string why;
    const auto ear = openOr(model, why);
    if (ear == nullptr) return 1;
    std::vector<std::int64_t> checked;
    std::vector<std::int64_t> cleared;
    for (int i = 0; i < 60; ++i) {
        stepOf(*ear, i);
        checked.push_back(ear->checkUs());
        const auto from = std::chrono::steady_clock::now();
        ear->reset();
        cleared.push_back(std::chrono::duration_cast<std::chrono::microseconds>(std::chrono::steady_clock::now() - from).count());
    }
    std::sort(checked.begin(), checked.end());
    std::sort(cleared.begin(), cleared.end());
    std::printf("%zu states, %.1f MiB per bank: checking a step %lld us, clearing %lld us\n", ear->states(), static_cast<double>(ear->bankBytes()) / 1048576.0,
                static_cast<long long>(checked[30]), static_cast<long long>(cleared[30]));
    return failures == 0 ? 0 : 1;
}

#ifdef COUNT_ALLOCATIONS
int countAllocations() {
    const Model model(healthy());
    std::string why;
    const auto ear = openOr(model, why);
    if (ear == nullptr) return 1;
    int bad = 0;
    const long before = allocations.load();
    for (int i = 0; i < 200; ++i) {
        speak(ear->audio(), i);
        if (ear->step() != Outcome::Ok) ++bad;
        if (i % 50 == 49) ear->reset();
    }
    const long used = allocations.load() - before;
    std::printf("ear allocations and frees in 200 steps: %ld\n", used);
    return used == 0 && bad == 0 ? 0 : 1;
}
#endif

}  // namespace

int main(int argc, char** argv) {
    const std::string mode = argc > 1 ? argv[1] : "";
    if (mode == "race") return race();
    if (mode == "bench") return bench();
#ifdef COUNT_ALLOCATIONS
    if (mode == "alloc") return countAllocations();
#endif
    walksAndResets();
    badStepsNeverLeaveDirtyState();
    refusesWhatItCannotRun();
    everyCallMayFail();
    require(mockAlive() == 0, "最后还剩 " + std::to_string(mockAlive()) + " 样东西");
    if (failures != 0) return 1;
    std::printf("ear selftest OK (%d checks)\n", checks);
    return 0;
}
