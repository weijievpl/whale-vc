/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
// T-189 主机单测用（不进 APK）：电脑没有半精度指令，这里「每算一步就舍入成半精度」来模拟，
// 代替 whale_decoder_half.cpp 链接进测试用的动态库；内核代码和手机上那份是同一套模板。
#include "whale_decoder_kernels.hpp"

namespace {

struct SoftHalfLanes {
    using F = decoder::FloatLanes;
    using Scalar = float;
    using Vec = F::Vec;

    /** 留 11 位有效数字；太小的按次正规数的格子取整，太大的变成无穷大——和真的半精度一样。 */
    static Vec cut(Vec v) {
        const Vec c = v * F::splat(8193.0F);
        const Vec normal = c - (c - v);
        const Vec grid = F::splat(0.75F);
        const Vec tiny = (v + grid) - grid;
        const Vec size = v < F::splat(0.0F) ? -v : v;
        const Vec kept = size < F::splat(6.1035156e-5F) ? tiny : normal;
        const Vec huge = v / F::splat(0.0F);
        return size >= F::splat(65520.0F) ? huge : kept;
    }
    static float scalar(float v) {
        float lane[8];
        F::store(lane, cut(F::splat(v)));
        return lane[0];
    }
    static Vec load(const float* p) { return F::load(p); }
    static Vec wide(const float* p) { return F::load(p); }
    static void store(float* p, Vec v) { F::store(p, v); }
    static Vec splat(float v) { return cut(F::splat(v)); }
    static Vec add(Vec a, Vec b) { return cut(a + b); }
    static Vec sub(Vec a, Vec b) { return cut(a - b); }
    static Vec mul(Vec a, Vec b) { return cut(a * b); }
    static Vec max(Vec a, Vec b) { return F::max(a, b); }
    static Vec fma(Vec sum, Vec a, Vec b) { return cut(sum + a * b); }
    static Vec fms(Vec sum, Vec a, Vec b) { return cut(sum - a * b); }
    template <int Lane>
    static Vec fmaLane(Vec sum, Vec a, Vec b) { return cut(sum + a * F::splat(b[Lane])); }
};

const whale_decoder::Engine kSoftHalf = decoder::Doors<SoftHalfLanes>::engine();

}  // namespace

const whale_decoder::Engine* whale_decoder::halfEngine() noexcept { return &kSoftHalf; }
