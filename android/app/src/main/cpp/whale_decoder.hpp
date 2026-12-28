/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
// T-189 声码器：把「声学特征 + 音高」变成波形的那半张网，自己用 C++ 算，不再交给 ORT。
//
// 结构和 RVC 的 NSF-HiFiGAN 一模一样，只换了算法（精确快速卷积，不是近似）和精度（半精度）：
//   音源（正弦 + 气声）→ 第一层卷积 → 每级：上采样 + 音源注入 → 3 个残差块取平均 → 最后一层卷积 → 重采样到 48k。
// 六种模板只差上采样的级数、倍率和核长，都由 Shape 说明；凑不成这个结构的一律拒绝打开，不猜。
//
// 跨块的状态：每层卷积往前看的那几行留在这里，下一块从真实的过去接着算。接不接得上只看样本时钟，见 decode。
//
// 本文件只有声明。半精度那份内核单独编译（带半精度指令），所以这里不放任何内联函数或模板：
// 链接器会在同名的内联函数里随便挑一份，挑到带半精度指令的那份，老芯片上就崩了。
#pragma once

namespace whale_decoder {

constexpr int kMaxStages = 5;
constexpr int kMaxFrames = 64;
constexpr int kMaxWorkers = 8;
constexpr int kResidual = 18;       // 每级 3 个残差块 × 3 组 × 2 层
constexpr int kFramesPerSecond = 100;
constexpr int kOutputPerFrame = 480;  // 输出固定 48k
constexpr int kMaxGroups = 2 * kMaxStages + 2;

struct StageShape {
    int up;        // 上采样倍率
    int taps;      // 转置卷积的核长
    int channels;  // 出来几个通道，16 的倍数
};

struct Shape {
    int rate;      // 32000 / 40000 / 48000
    int features;  // 声学特征几个通道，8 的倍数
    int first;     // 第一层卷积出来几个通道，16 的倍数
    int stages;
    StageShape stage[kMaxStages];
    int frames;    // 一次最多解多少帧
};

/**
 * 权重按固定顺序首尾相接。
 * 单精度的：音源那一层的权重、偏置，重采样滤波器（48k 没有）。
 * 半精度的：第一层卷积 [出][进][7] + 偏置；每级依次是上采样 [进][出][核长] + 偏置、音源注入 [出][核长] + 偏置、
 * 18 层残差卷积 [出][进][抽头] + 偏置；最后一层卷积 [进][7]。
 */
struct Weights {
    const float* floats;
    long long floatCount;
    const unsigned short* halves;
    long long halfCount;
};

/** 每种结构该有多少个数；结构不认识返回 false。 */
bool measure(const Shape& shape, long long* floats, long long* halves) noexcept;

struct Request {
    const float* features;  // [通道][stride]
    int stride;
    int from;               // 从 features 的第几帧开始解
    int frames;             // 解几帧
    int keep;               // 下一块从这一块的第几帧接着算，那之前的历史留下来；0 = 不留
    const float* pitch;     // frames 个，Hz，0 = 清音
    float phase;            // 第一帧起点的正弦相位（周）
    long long start;        // 第一帧在样本时钟上的位置（帧），气声也按它取，前后两块重叠的地方完全一样
    float noise;            // 气声的大小，平时是 1
    bool warm;              // 由 decode 自己判断，调用方不用填
};

enum Kind { kFloat = 0, kHalf = 1 };

enum Code {
    kFresh = 0,        // 从头算的：前面没有历史，或者历史接不上
    kContinued = 1,    // 接着上一块算的
    kUnsupported = -1,
    kBadInput = -2,
    kNoMemory = -3,
    kNotFinite = -4,   // 算出了无穷大或非数，这一块不能用
};

struct Machine;

/** 一种精度的一整套内核。一次解码拆成固定的几十步，每步再切成互不相干的小段，由 whale_decoder.cpp 分给各线程。 */
struct Engine {
    /** 所有工作缓冲在这里一次性备好；内存不够返回 nullptr。 */
    Machine* (*open)(const Shape& shape, const Weights& weights, int workers, int budgetBytes);
    void (*close)(Machine* machine);
    long long (*bytes)(const Machine* machine);
    int (*steps)(const Machine* machine);
    /** 这一步算在哪一类用时里：0 = 音源和第一层，1 + 2i = 第 i 级上采样，2 + 2i = 第 i 级残差，最后一类 = 收尾。 */
    int (*group)(const Machine* machine, int step);
    void (*begin)(Machine* machine, const Request& request);
    /** 这一步有多少行、一次领多少行。 */
    int (*total)(const Machine* machine, int step);
    int (*unit)(const Machine* machine, int step);
    /** 开始这一步之前由一个线程做：接上历史、留下历史、两头补零。 */
    void (*prepare)(Machine* machine, int step);
    void (*work)(Machine* machine, int step, int from, int count, int worker);
    const float* (*audio)(const Machine* machine);
};

const Engine& floatEngine() noexcept;
/** 这个文件没有按半精度编译时返回 nullptr。 */
const Engine* halfEngine() noexcept;
/** 这台机器能不能用半精度那份：编译进来了，而且芯片支持。 */
bool halfReady() noexcept;

struct Decoder;

/** workers 含调用 decode 的那条线程，其余的在这里就开好，继承当前线程的核掩码、优先级和名字。失败返回 nullptr，原因写进 code。 */
Decoder* open(Kind kind, const Shape& shape, const Weights& weights, int workers, int budgetBytes, int* code);
void close(Decoder* decoder);
long long bytes(const Decoder& decoder) noexcept;

/**
 * 解一块，返回 Code。成功时 audio 指向 frames × 480 个 48k 样本，下次调用前有效。
 *
 * 历史接得上的条件只有一个：上一块成功了，lineage 没变，而且这一块正好从上一块留历史的地方开始。
 * 静音跳块、丢块、换音色、换档、暂停恢复都会让其中一条不成立，旧历史当场作废，从零开始。
 * 不分配内存，不读写文件。同一个解码器同时只能有一条线程调用。
 */
int decode(Decoder& decoder, const Request& request, long long lineage, const float** audio) noexcept;

/** 立刻作废历史。 */
void forget(Decoder& decoder) noexcept;

/** 打开以来各类步骤一共用了多少纳秒，见 Engine::group。 */
void spent(const Decoder& decoder, long long* nanos, int groups) noexcept;

}  // namespace whale_decoder
