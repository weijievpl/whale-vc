/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
// T-189 声码器：几条线程怎么分活，历史什么时候能接、什么时候作废。JNI 在 whale_decoder_jni.cpp。
#include "whale_decoder.hpp"

#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstddef>
#include <cstdint>
#include <mutex>
#include <new>
#include <system_error>
#include <thread>
#include <vector>

#if defined(__linux__) && defined(__aarch64__)
#include <sys/auxv.h>
#endif

#include "whale_decoder_kernels.hpp"

namespace whale_decoder {

namespace {

const Engine kFloatEngine = decoder::Doors<decoder::FloatLanes>::engine();

long long nowNs() noexcept {
    return std::chrono::duration_cast<std::chrono::nanoseconds>(std::chrono::steady_clock::now().time_since_epoch()).count();
}

/**
 * 几条线程合算一块。活拆成固定的几十步，一步里的行谁有空谁领；一步的行全部算完就开下一步，
 * 不要求每条线程都到场——帮手被系统晾在一边、一行都没领到的时候，谁也不用等它。
 *
 * ticket_ 一个数里装着「第几块 | 第几步 | 领到第几行」，领活就是对它做一次比较交换：
 * 只要其中任何一样变了，迟到的线程就领不到，不会把上一块的活算进这一块。
 */
class Crew {
public:
    Crew(const Engine& engine, Machine* machine, int workers) : engine_(engine), machine_(machine), steps_(engine.steps(machine)) {
        helpers_.reserve(static_cast<std::size_t>(workers));  // 先占好位置：开了线程之后再出内存错误就收不了场
        for (int id = 1; id < workers; ++id) {
            try {
                helpers_.emplace_back([this, id] { help(id); });
            } catch (const std::system_error&) {
                break;  // 开不出来就少几个人，照样能算
            }
        }
    }

    ~Crew() {
        {
            const std::lock_guard<std::mutex> hold(lock_);
            closing_ = true;
        }
        bell_.notify_all();
        for (std::thread& helper : helpers_) helper.join();
    }

    Crew(const Crew&) = delete;
    Crew& operator=(const Crew&) = delete;

    void run(const Request& request) noexcept {
        engine_.begin(machine_, request);
        for (int step = 0; step < steps_; ++step) {
            totals_[step].store(engine_.total(machine_, step), std::memory_order_relaxed);
            units_[step].store(engine_.unit(machine_, step), std::memory_order_relaxed);
        }
        ++call_;
        mark_ = nowNs();
        open(0);
        if (!helpers_.empty()) {
            {
                const std::lock_guard<std::mutex> hold(lock_);
                rung_ = call_;
            }
            bell_.notify_all();
        }
        labour(0);
    }

    long long spent(int group) const noexcept { return spent_[group]; }

private:
    static constexpr int kMostSteps = 128;

    static int stepOf(std::uint64_t ticket) noexcept { return static_cast<int>((ticket >> 32U) & 0xFFFFU); }

    /** 前一步已经全部算完：做这一步的准备，再放人进来领。只会有一条线程走到这里。 */
    void open(int step) noexcept {
        if (step < steps_) {
            engine_.prepare(machine_, step);
            left_.store(totals_[step].load(std::memory_order_relaxed), std::memory_order_relaxed);
        }
        const std::uint64_t head = (static_cast<std::uint64_t>(call_ & 0xFFFFU) << 16U) | static_cast<std::uint64_t>(step);
        ticket_.store(head << 32U, std::memory_order_release);
    }

    void close(int step) noexcept {
        const long long now = nowNs();
        spent_[engine_.group(machine_, step)] += now - mark_;
        mark_ = now;
    }

    void labour(int worker) noexcept {
        std::uint64_t seen = ticket_.load(std::memory_order_acquire);
        int spins = 0;
        for (;;) {
            const int step = stepOf(seen);
            if (step >= steps_) return;
            const int next = static_cast<int>(seen & 0xFFFFFFFFU);
            const int total = totals_[step].load(std::memory_order_relaxed);
            if (next >= total) {
                rest(++spins);
                seen = ticket_.load(std::memory_order_acquire);
                continue;
            }
            int want = units_[step].load(std::memory_order_relaxed);
            if (want > total - next) want = total - next;
            if (!ticket_.compare_exchange_weak(seen, seen + static_cast<std::uint64_t>(want), std::memory_order_acq_rel, std::memory_order_acquire)) continue;
            spins = 0;
            engine_.work(machine_, step, next, want, worker);
            if (left_.fetch_sub(want, std::memory_order_acq_rel) == want) {
                close(step);
                open(step + 1);
            }
            seen = ticket_.load(std::memory_order_acquire);
        }
    }

    static void rest(int spins) noexcept {
#if defined(__aarch64__)
        __asm__ __volatile__("yield");
#endif
        if (spins > 4096) std::this_thread::yield();
    }

    void help(int worker) {
        unsigned seen = 0;
        for (;;) {
            {
                std::unique_lock<std::mutex> hold(lock_);
                bell_.wait(hold, [&] { return closing_ || rung_ != seen; });
                if (closing_) return;
                seen = rung_;
            }
            labour(worker);
        }
    }

    const Engine& engine_;
    Machine* const machine_;
    const int steps_;
    std::vector<std::thread> helpers_;

    std::atomic<std::uint64_t> ticket_{~0ULL};
    std::atomic<int> left_{0};
    std::atomic<int> totals_[kMostSteps] = {};
    std::atomic<int> units_[kMostSteps] = {};
    unsigned call_ = 0;
    long long mark_ = 0;
    long long spent_[kMaxGroups] = {};

    std::mutex lock_;
    std::condition_variable bell_;
    unsigned rung_ = 0;
    bool closing_ = false;
};

bool known(const Shape& s) noexcept {
    if (s.rate != 32000 && s.rate != 40000 && s.rate != 48000) return false;
    if (s.features < 8 || s.features > 1024 || s.features % 8 != 0) return false;
    if (s.first < 16 || s.first > 1024 || s.first % 16 != 0) return false;
    if (s.stages < 1 || s.stages > kMaxStages || s.frames < 1 || s.frames > kMaxFrames) return false;
    int samples = 1;
    for (int i = 0; i < s.stages; ++i) {
        const StageShape& stage = s.stage[i];
        if (stage.channels < 16 || stage.channels > 1024 || stage.channels % 16 != 0) return false;
        // 核长减倍率要能对半分，出来的长度才正好是进去的 up 倍。
        if (stage.up < 2 || stage.up > 16 || stage.taps < stage.up || stage.taps > 32 || (stage.taps - stage.up) % 2 != 0) return false;
        samples *= stage.up;
        if (samples > 480) return false;
    }
    return samples == s.rate / kFramesPerSecond;
}

}  // namespace

bool measure(const Shape& shape, long long* floats, long long* halves) noexcept {
    if (!known(shape)) return false;
    *floats = 2 + (shape.rate == 48000 ? 0 : (shape.rate == 40000 ? 144 : 72));
    long long total = (7LL * shape.features + 1) * shape.first;
    long long in = shape.first;
    int stride = shape.rate / kFramesPerSecond;
    for (int i = 0; i < shape.stages; ++i) {
        const long long out = shape.stage[i].channels;
        stride /= shape.stage[i].up;
        total += in * out * shape.stage[i].taps + out;
        total += out * (stride > 1 ? 2 * stride : 1) + out;
        total += out * out * (3 + 7 + 11) * 6 + out * kResidual;
        in = out;
    }
    *halves = total + 7 * in;
    return true;
}

const Engine& floatEngine() noexcept { return kFloatEngine; }

bool halfReady() noexcept {
    if (halfEngine() == nullptr) return false;
#if defined(__linux__) && defined(__aarch64__)
    // 标量和向量的半精度指令都要有。
    const unsigned long has = getauxval(AT_HWCAP);
    return (has & (1UL << 9U)) != 0 && (has & (1UL << 10U)) != 0;
#else
    return true;
#endif
}

struct Decoder {
    const Engine& engine;
    Machine* machine;
    Shape shape;
    Crew crew;
    bool ready = false;       // 有没有留着历史
    long long expected = 0;   // 历史接的是哪一帧
    long long lineage = 0;

    Decoder(const Engine& e, Machine* m, const Shape& s, int workers) : engine(e), machine(m), shape(s), crew(e, m, workers) {}
};

Decoder* open(Kind kind, const Shape& shape, const Weights& weights, int workers, int budgetBytes, int* code) {
    long long floats = 0;
    long long halves = 0;
    *code = kBadInput;
    if (!measure(shape, &floats, &halves) || weights.floats == nullptr || weights.halves == nullptr || weights.floatCount != floats ||
        weights.halfCount != halves || workers < 1 || workers > kMaxWorkers || budgetBytes < 1) {
        return nullptr;
    }
    *code = kUnsupported;
    if (kind == kHalf && !halfReady()) return nullptr;
    const Engine& engine = kind == kHalf ? *halfEngine() : floatEngine();
    *code = kNoMemory;
    Machine* machine = nullptr;
    try {
        machine = engine.open(shape, weights, workers, budgetBytes);
        if (machine == nullptr) return nullptr;
        auto* decoder = new Decoder(engine, machine, shape, workers);
        *code = kFresh;
        return decoder;
    } catch (const std::bad_alloc&) {
        engine.close(machine);
        return nullptr;
    }
}

void close(Decoder* decoder) {
    if (decoder == nullptr) return;
    const Engine& engine = decoder->engine;
    Machine* machine = decoder->machine;
    delete decoder;  // 先让帮手都退出，再释放它们用的内存
    engine.close(machine);
}

long long bytes(const Decoder& decoder) noexcept { return decoder.engine.bytes(decoder.machine); }

int decode(Decoder& d, const Request& asked, long long lineage, const float** audio) noexcept {
    Request request = asked;
    request.warm = d.ready && d.lineage == lineage && d.expected == asked.start;
    // 从这里起旧历史已经用掉；这一块没有成功，下一块就从头来。
    d.ready = false;
    if (asked.features == nullptr || asked.pitch == nullptr || asked.frames < 1 || asked.frames > d.shape.frames || asked.from < 0 ||
        asked.stride < 1 || asked.from > asked.stride - asked.frames || asked.keep < 0 || asked.keep > asked.frames || !std::isfinite(asked.phase)) {
        return kBadInput;
    }
    d.crew.run(request);
    const float* made = d.engine.audio(d.machine);
    const int count = asked.frames * kOutputPerFrame;
    for (int i = 0; i < count; ++i) {
        if (!std::isfinite(made[i])) return kNotFinite;
    }
    *audio = made;
    if (asked.keep > 0) {
        d.ready = true;
        d.expected = asked.start + asked.keep;
        d.lineage = lineage;
    }
    return request.warm ? kContinued : kFresh;
}

void forget(Decoder& decoder) noexcept { decoder.ready = false; }

void spent(const Decoder& decoder, long long* nanos, int groups) noexcept {
    for (int i = 0; i < groups; ++i) nanos[i] = i < kMaxGroups ? decoder.crew.spent(i) : 0;
}

}  // namespace whale_decoder
