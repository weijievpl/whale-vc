/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
// T-187 G0：声码器里最贵的一级残差卷积（R1）的测速桩。只测速，实时变声一行都不经过这里。
//
// 这一级是 3 个残差块（核长 3 / 7 / 11），每块 3 组、每组两层卷积（扩张 1 / 3 / 5，再接扩张 1），最后三块取平均。
// 同一份权重、同一段输入，比较两种算法：逐点直接卷积；精确快速卷积（7 / 11 抽头用 32 点实数变换，3 抽头用 Winograd）。
//
// 本文件只有声明。半精度那份内核单独编译（带半精度指令），所以这里不放任何内联函数或模板：
// 链接器会在同名的内联函数里随便挑一份，挑到带半精度指令的那份，老芯片上就崩了。
#pragma once

namespace whale_g0 {

constexpr int kBlocks = 3;
constexpr int kUnits = 3;
constexpr int kConvs = kBlocks * kUnits * 2;
constexpr int kChannelStep = 16;  // 通道数必须是它的倍数

struct ConvSpec {
    int taps;             // 3 / 7 / 11
    int dilation;         // 1 / 3 / 5
    const float* weight;  // [出][进][抽头]
    const float* bias;    // [出]
};

struct StageSpec {
    int channels;  // 16 的倍数
    ConvSpec conv[kConvs];
};

enum Method { kDirect = 0, kFast = 1 };

/** 一起干活的几个线程；小核排在最后。 */
struct Crew;
/** 从 [0, total) 里领一段；大核一次领 unit 行，小核一次领 smallUnit 行，快收尾时小核不再领，免得大家等它。领不到返回 false。 */
bool take(Crew& crew, int worker, int total, int unit, int smallUnit, int* from, int* count) noexcept;
/** 所有人到齐才往下走。 */
void meet(Crew& crew) noexcept;

struct Compiled;
struct Work;

/** 一种精度的一整套内核。 */
struct Engine {
    /** 把权重换成内核要的摆法；内存不够返回 nullptr。 */
    Compiled* (*compile)(const StageSpec& spec, Method method);
    long long (*bytes)(const Compiled* compiled);
    void (*release)(Compiled* compiled);
    /** budgetBytes：每个大核一次处理多少中间数据，决定吃不吃得进二级缓存。 */
    Work* (*open)(const Compiled* compiled, int positions, int workers, int budgetBytes);
    void (*close)(Work* work);
    /** 输入、输出都是 [通道][位置]。 */
    void (*load)(Work* work, const float* input);
    void (*store)(const Work* work, float* output);
    /** 每个线程各调一次，一起算完一遍。 */
    void (*run)(Work* work, Crew& crew, int worker);
};

/** 位 0 = 半精度，1 = 8 位点积，2 = 8 位矩阵乘，3 = SVE；不是 64 位 ARM 时是 0。 */
int features() noexcept;

/**
 * 开 workers 个新线程一起把整级算 rounds 遍，每遍用了多少纳秒写进 times。
 * cores 是各线程绑的核，负数就不绑；小核排在最后 smalls 个。
 */
void runCrew(const Engine& engine, Work* work, const int* cores, int workers, int smalls, long long* times, int rounds);

const Engine& floatEngine() noexcept;
/** 这个文件没有按半精度编译时（比如在电脑上跑单测）返回 nullptr；手机支不支持由调用方先问清楚。 */
const Engine* halfEngine() noexcept;

}  // namespace whale_g0
