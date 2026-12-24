/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
#pragma once

#include <cstdint>
#include <limits>

/**
 * T-122：实时变声的纯数值热路径（C++17 内核，不含 JNI）。
 *
 * - 无状态、noexcept、零堆分配：跨块状态（时间轴、上一块、尾巴、增益末值）仍由 Kotlin 侧持有，
 *   缓冲全部由调用方预分配，临时窗口放在栈上且有固定上限。
 * - 与 Kotlin 参考实现（RvcResampler.Core / NativeSola / RmsEnvelopeMix）逐位一致，
 *   唯一例外是 applyDecibelRamp（见其说明）。SIMD 只让互相独立的累加或输出点并行，
 *   每一路内部的运算次序与 Kotlin 相同，浮点舍入因此也相同。
 * - 必须带 -ffp-contract=off 编译：arm64 默认会把乘加合成 FMA，少一次舍入就不再逐位一致。
 * - 指针与长度由 JNI 桥先校验。返回 kRejected = 没有写过输出，请改用 Kotlin 参考实现。
 */
namespace whale_hotpath {

/** 与 Kotlin WhaleHotPath.REJECTED 相同（Int.MIN_VALUE，不会与合法的位移或样本数混淆）。 */
inline constexpr std::int32_t kRejected = std::numeric_limits<std::int32_t>::min();

/** 三次插值需要的历史样本数（RvcResampler.HISTORY）。 */
inline constexpr int kHistory = 3;

/** SOLA 每段声音（淡化长度 + 单侧搜索范围）的栈上上限；出货参数是 1584 + 408 = 1992。 */
inline constexpr int kMaxSolaWindow = 4096;

/** 单块样本数上限：远大于最大档位的 24,000，同时保证样本下标能被 float 精确表示。 */
inline constexpr int kMaxSamples = 1 << 22;

struct ResampleResult {
    std::int32_t count;  // 写入 out 的样本数；kRejected = 时间轴或倍率不支持
    double position;     // 下一个输出点在全局源坐标中的位置
};

/**
 * 绝对时间轴重采样到 48k（4 点 Catmull-Rom 或 2 点线性），对应 RvcResampler.Core.processInto 的非直通分支。
 *
 * 四个输出点一组并行计算；位置仍逐点累加（不能写成 position + i × ratio，那样舍入就变了）。
 *
 * @param history 全局 blockStart−3 .. blockStart−1 的样本
 * @param ratio 源采样率 / 48000
 * @param base blockStart − 3
 * 输出放不下时只推进时间轴、不再写入，与参考实现相同。
 */
ResampleResult resample(const float* source, int sourceLength, const float (&history)[kHistory],
                        double ratio, double position, std::int64_t base, bool cubic,
                        float* out, int outCapacity) noexcept;

struct SolaBlock {
    const float* reference;  // 上一块在同一时刻的延续（previousY + block + previousD），长 ≥ fade + searchHalf
    const float* current;    // 本块生成器输出，长 ≥ max(block, fade) + searchHalf
    const float* gainIn;     // 等增益淡入表，长 fade
    const float* powerIn;    // 等功率淡入表，长 fade
    const float* powerOut;   // 等功率淡出表，长 fade
    int block;
    int fade;
    int searchHalf;  // 搜索范围 ±searchHalf
    bool adaptive;  // 按相关度在等功率与等增益之间过渡；false = 纯等增益
};

/**
 * 在 ±searchHalf 内找相关度最高的位移 d 并按它交叉淡化，写 out[0, block)；返回该位移。
 * d ≥ 0：本块从 current[d] 播起，开头就淡化。d < 0：本块在接缝之前没有声音，先接着放 reference 的 −d 个样本，再从 current[0] 淡入。
 */
std::int32_t solaSplice(const SolaBlock& in, float* out) noexcept;

/** 固定淡化：out[0, block) = 上一块尾巴淡出 + 本块淡入（权重表长 overlap）。 */
void fixedFade(const float* tail, const float* current, const float* gainIn, const float* powerIn,
               const float* powerOut, int block, int overlap, bool adaptive, float* out) noexcept;

/** A4：逐帧 RMS，末帧可不满；envelope 长度须为 ceil(length / frame)。 */
void frameRms(const float* samples, int length, int frame, float* envelope) noexcept;

/** A4：帧增益在相邻帧中心之间线性插值，原地乘到 samples 上（首末帧中心之外取端点增益）。 */
void applyFrameGains(float* samples, int length, const float* gains, int gainCount, int frame) noexcept;

/** matchEnvelope 的帧数上限（帧表放在栈上）；出货的最长一块是 24,000 / 480 = 50 帧。 */
inline constexpr int kMaxEnvelopeFrames = 128;

/** 按 frame 分帧的帧数，末帧可不满。 */
inline constexpr std::int64_t frameCount(int length, int frame) noexcept {
    return (static_cast<std::int64_t>(length) + frame - 1) / frame;
}

/**
 * T-130：整块音量包络匹配（Kotlin RmsEnvelopeMix.applyWith），原地。等于 frameRms → 每帧增益 → applyFrameGains 连做，
 * 帧增益 = 输入帧 RMS^(1 − rate) × 输出帧 RMS^(rate − 1)，夹到 [0, 4]。
 * 调用方保证 length ≥ 1、frame ≥ 1、inputFrames ≥ 1、frameCount(length, frame) ≤ kMaxEnvelopeFrames。
 */
void matchEnvelope(float* samples, int length, const float* inputEnvelope, int inputFrames, float rate,
                   int frame) noexcept;

/**
 * A4 平滑增益：每帧从上一帧末值线性（dB 域）走到本帧值，原地乘到 samples 上。
 * 参考实现逐样本调用 pow；这里每帧只算两次 pow，帧内用 double 几何递推，
 * 增益与参考实现相差不超过 2 ulp（约 2.4e-7，即 −130 dB 以下）。
 */
void applyDecibelRamp(float* samples, int length, const float* frameDb, int frame, float previousDb) noexcept;

}  // namespace whale_hotpath
