/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
#pragma once

#include <cfloat>
#include <cstddef>
#include <cstdint>
#include <cstring>

/**
 * T-141：音色检索内核。直接在只读映射的索引文件上算，特征不进 Java 堆。
 *
 * 一行特征：找最近的一组 → 在组里找最近的 8 条 → 按 1/距离² 加权平均 → 按比例混回这一行（原地改写）。
 * 与 FaissIvfIndex.kt 里的 Kotlin 参考实现逐位一致：距离固定分 16 路累加，编译选项禁止合并乘加。
 *
 * - 文件是外来数据。每次调用都从文件头重新推出各段位置，总长对不上就拒绝；组的范围和特征编号用到时再查，
 *   越界的当作没有，所以文件坏了也读不到映射外面去。
 * - noexcept、零堆分配、不留状态；工作区在栈上，最多 16 KB。
 */
namespace whale_index {

inline constexpr int kTop = 8;
inline constexpr int kMaxDim = 4096;
/** 一次最多几行；引擎每块 50 行。 */
inline constexpr int kMaxRows = 512;
inline constexpr std::int64_t kHeaderBytes = 20;
/** 比例不超过这个数就不查：听不出来。 */
inline constexpr float kLowestRate = 0.01F;

/** 索引文件里的各段；指针都指着映射的文件。 */
struct Index {
    int lists = 0;
    int dim = 0;
    int total = 0;
    const unsigned char* starts = nullptr;     // int32[lists + 1]
    const unsigned char* centroids = nullptr;  // float32[lists · dim]
    const unsigned char* ids = nullptr;        // int32[total]
    const unsigned char* vectors = nullptr;    // float32[total · dim]，按编号排
};

namespace detail {

typedef float F32x4 __attribute__((vector_size(16)));

inline std::int32_t intAt(const unsigned char* table, std::int64_t at) noexcept {
    std::int32_t v;
    std::memcpy(&v, table + 4 * at, sizeof v);
    return v;
}

inline float floatAt(const unsigned char* table, std::int64_t at) noexcept {
    float v;
    std::memcpy(&v, table + 4 * at, sizeof v);
    return v;
}

inline F32x4 load4(const void* p) noexcept {
    F32x4 v;
    std::memcpy(&v, p, sizeof v);
    return v;
}

inline void store4(float* p, F32x4 v) noexcept { std::memcpy(p, &v, sizeof v); }

/** 16 路累加收成一个数；次序与 Kotlin 的 gather 相同。 */
inline float gather(const F32x4 (&lane)[4]) noexcept {
    const F32x4 s = (lane[0] + lane[1]) + (lane[2] + lane[3]);
    return (s[0] + s[1]) + (s[2] + s[3]);
}

/** Σ(a − b)²，b 在文件里。 */
inline float squaredGap(const float* a, const unsigned char* b, int n) noexcept {
    F32x4 lane[4] = {};
    int i = 0;
    for (; i + 16 <= n; i += 16) {
        for (int k = 0; k < 4; ++k) {
            const F32x4 gap = load4(a + i + 4 * k) - load4(b + 4 * (i + 4 * k));
            lane[k] += gap * gap;
        }
    }
    float sum = gather(lane);
    for (; i < n; ++i) {
        const float gap = a[i] - floatAt(b, i);
        sum += gap * gap;
    }
    return sum;
}

/** to += from · share，from 在文件里。 */
inline void addScaled(float* to, const unsigned char* from, float share, int n) noexcept {
    int i = 0;
    for (; i + 4 <= n; i += 4) store4(to + i, load4(to + i) + load4(from + 4 * i) * share);
    for (; i < n; ++i) to[i] += floatAt(from, i) * share;
}

/** 最近的 8 条，由近到远；一样近的，先遇到的在前。 */
struct Nearest {
    float distance[kTop] = {};
    int id[kTop] = {};
    int count = 0;

    void offer(float gap, int candidate) noexcept {
        if (!(gap < FLT_MAX)) return;
        int at = kTop - 1;
        if (count < kTop) {
            at = count++;
        } else if (!(gap < distance[at])) {
            return;
        }
        for (; at > 0 && distance[at - 1] > gap; --at) {
            distance[at] = distance[at - 1];
            id[at] = id[at - 1];
        }
        distance[at] = gap;
        id[at] = candidate;
    }
};

/** 离 row 最近的一组；空着的组不算。没有可用的组时为 −1。 */
inline int nearestList(const Index& index, const float* row) noexcept {
    int best = -1;
    float closest = FLT_MAX;
    for (int list = 0; list < index.lists; ++list) {
        if (intAt(index.starts, list) >= intAt(index.starts, std::int64_t{list} + 1)) continue;
        const float gap = squaredGap(row, index.centroids + 4 * std::int64_t{list} * index.dim, index.dim);
        if (gap < closest) {
            closest = gap;
            best = list;
        }
    }
    return best;
}

}  // namespace detail

/** 认出索引文件并算出各段位置；种类不对、数字离谱、总长对不上时返回 false。 */
inline bool open(const unsigned char* file, std::int64_t bytes, Index& out) noexcept {
    if (file == nullptr || bytes < kHeaderBytes || std::memcmp(file, "ATRIIDX1", 8) != 0) return false;
    const std::int64_t lists = detail::intAt(file, 2);
    const std::int64_t dim = detail::intAt(file, 3);
    const std::int64_t total = detail::intAt(file, 4);
    if (lists <= 0 || dim <= 0 || dim > kMaxDim || total <= 0) return false;
    // dim 不超过 4096，另外两个不超过 2^31，下面的乘法都在 64 位以内。
    const std::int64_t centroids = kHeaderBytes + 4 * (lists + 1);
    const std::int64_t ids = centroids + 4 * lists * dim;
    const std::int64_t vectors = ids + 4 * total;
    if (vectors + 4 * total * dim != bytes) return false;
    out.lists = static_cast<int>(lists);
    out.dim = static_cast<int>(dim);
    out.total = static_cast<int>(total);
    out.starts = file + kHeaderBytes;
    out.centroids = file + centroids;
    out.ids = file + ids;
    out.vectors = file + vectors;
    return true;
}

/** 把一行特征往索引里最像的 8 条上靠 rate 这么多；一条都找不到时原样不动。 */
inline void mixRow(const Index& index, float* row, float rate) noexcept {
    if (!(rate > kLowestRate)) return;
    if (rate > 1.0F) rate = 1.0F;
    const int list = detail::nearestList(index, row);
    if (list < 0) return;
    const int from = detail::intAt(index.starts, list);
    const int to = detail::intAt(index.starts, std::int64_t{list} + 1);
    if (from < 0 || to > index.total) return;

    detail::Nearest nearest;
    for (int slot = from; slot < to; ++slot) {
        const int id = detail::intAt(index.ids, slot);
        if (id < 0 || id >= index.total) continue;
        nearest.offer(detail::squaredGap(row, index.vectors + 4 * std::int64_t{id} * index.dim, index.dim), id);
    }

    float weight[kTop] = {};
    double sum = 0.0;
    for (int i = 0; i < nearest.count; ++i) {
        const float gap = nearest.distance[i] > 1e-12F ? nearest.distance[i] : 1e-12F;
        const double inverse = 1.0 / static_cast<double>(gap);
        weight[i] = static_cast<float>(inverse * inverse);
        sum += static_cast<double>(weight[i]);
    }
    if (!(sum > 0.0)) return;

    float blended[kMaxDim];
    std::memset(blended, 0, static_cast<std::size_t>(index.dim) * sizeof(float));
    for (int i = 0; i < nearest.count; ++i) {
        const float share = static_cast<float>(static_cast<double>(weight[i]) / sum);
        detail::addScaled(blended, index.vectors + 4 * std::int64_t{nearest.id[i]} * index.dim, share, index.dim);
    }
    const float keep = 1.0F - rate;
    for (int j = 0; j < index.dim; ++j) row[j] = blended[j] * rate + keep * row[j];
}

}  // namespace whale_index
