/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
// T-187 G0：几个线程怎么分活、怎么等齐、怎么计时，以及芯片支持什么。JNI 在 whale_g0_jni.cpp。
#include "whale_g0_stage.hpp"

#include <atomic>
#include <chrono>
#include <thread>
#include <vector>

#if defined(__linux__)
#include <sched.h>
#endif
#if defined(__linux__) && defined(__aarch64__)
#include <sys/auxv.h>
#endif

#include "whale_g0_kernels.hpp"

namespace whale_g0 {

struct Crew {
    int workers = 1;
    int smalls = 0;
    std::atomic<int> next{0};
    std::atomic<int> arrived{0};
    std::atomic<unsigned> round{0};
};

/** 小核大约慢这么多倍：剩下的活大核很快就能收尾时，小核不再伸手。 */
constexpr int kSmallIsSlower = 5;

bool take(Crew& crew, int worker, int total, int unit, int smallUnit, int* from, int* count) noexcept {
    const int bigs = crew.workers - crew.smalls;
    const bool small = worker >= bigs && bigs > 0;
    int at = crew.next.load(std::memory_order_relaxed);
    for (;;) {
        const int left = total - at;
        if (left <= 0) return false;
        int want = small ? smallUnit : unit;
        if (small && left < want * kSmallIsSlower * bigs) return false;
        if (want > left) want = left;
        if (crew.next.compare_exchange_weak(at, at + want, std::memory_order_relaxed)) {
            *from = at;
            *count = want;
            return true;
        }
    }
}

void meet(Crew& crew) noexcept {
    const unsigned seen = crew.round.load(std::memory_order_acquire);
    if (crew.arrived.fetch_add(1, std::memory_order_acq_rel) + 1 == crew.workers) {
        crew.arrived.store(0, std::memory_order_relaxed);
        crew.next.store(0, std::memory_order_relaxed);
        crew.round.store(seen + 1, std::memory_order_release);
        return;
    }
    for (int spin = 0; crew.round.load(std::memory_order_acquire) == seen; ++spin) {
#if defined(__aarch64__)
        __asm__ __volatile__("yield");
#endif
        if (spin > 4096) std::this_thread::yield();
    }
}

namespace {
const Engine kFloat = g0::Doors<g0::FloatLanes>::engine();
}
const Engine& floatEngine() noexcept { return kFloat; }

int features() noexcept {
#if defined(__linux__) && defined(__aarch64__)
    const unsigned long first = getauxval(AT_HWCAP);
    const unsigned long second = getauxval(AT_HWCAP2);
    const bool half = (first & (1UL << 9)) != 0 && (first & (1UL << 10)) != 0;
    return (half ? 1 : 0) | ((first & (1UL << 20)) != 0 ? 2 : 0) | ((second & (1UL << 13)) != 0 ? 4 : 0) | ((first & (1UL << 22)) != 0 ? 8 : 0);
#else
    return 0;
#endif
}

namespace {

long long nowNs() noexcept {
    return std::chrono::duration_cast<std::chrono::nanoseconds>(std::chrono::steady_clock::now().time_since_epoch()).count();
}

void pinTo(int core) noexcept {
#if defined(__linux__)
    if (core < 0) return;
    cpu_set_t mask;
    CPU_ZERO(&mask);
    CPU_SET(static_cast<unsigned>(core), &mask);
    sched_setaffinity(0, sizeof(mask), &mask);
#else
    (void)core;
#endif
}

}  // namespace

void runCrew(const Engine& engine, Work* work, const int* cores, int workers, int smalls, long long* times, int rounds) {
    Crew crew;
    crew.workers = workers;
    crew.smalls = smalls;
    std::vector<std::thread> threads;
    threads.reserve(static_cast<std::size_t>(workers));
    // 线程开到一半开不出来就凑不齐人数，已经开的会一直等；这里只有几个线程，真开不出来就当场终止，比卡死好查。
    for (int id = 0; id < workers; ++id) {
        threads.emplace_back([&, id] {
            pinTo(cores[id]);
            for (int round = 0; round < rounds; ++round) {
                meet(crew);
                const long long from = nowNs();
                engine.run(work, crew, id);
                if (id == 0) times[round] = nowNs() - from;
            }
        });
    }
    for (auto& thread : threads) thread.join();
}

}  // namespace whale_g0
