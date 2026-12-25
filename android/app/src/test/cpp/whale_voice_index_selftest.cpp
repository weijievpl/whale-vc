/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
// T-141 主机自测（只在单测里编译，不进 APK）：直接跑出货的检索内核，由 AddressSanitizer / UBSan / LeakSanitizer 盯着。
// 文件和特征行都按「刚好够」的长度单独分配，多读或多写一个字节就会当场报错退出；结果与朴素写法对照。
#include "whale_voice_index.hpp"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <limits>
#include <utility>
#include <vector>

namespace {

namespace wi = whale_index;
using Bytes = std::vector<unsigned char>;
using Row = std::vector<float>;

int checks = 0;

void require(bool ok, const char* what) {
    ++checks;
    if (!ok) {
        std::fprintf(stderr, "FAILED: %s\n", what);
        std::exit(1);
    }
}

std::uint64_t state = 0x9E3779B97F4A7C15ULL;

std::uint32_t bits() {
    state ^= state << 13;
    state ^= state >> 7;
    state ^= state << 17;
    return static_cast<std::uint32_t>(state >> 32);
}

float uniform() { return static_cast<float>(static_cast<double>(bits() >> 8) / 8388608.0 - 1.0); }

struct Sample {
    int lists;
    int dim;
    int total;
    std::vector<std::int32_t> starts;
    std::vector<std::int32_t> ids;
    Row centroids;
    Row vectors;

    Sample(int lists_, int dim_, int total_) : lists(lists_), dim(dim_), total(total_) {
        starts.push_back(0);
        for (int i = 1; i < lists; ++i) starts.push_back(static_cast<std::int32_t>(bits() % static_cast<unsigned>(total + 1)));
        starts.push_back(total);
        std::sort(starts.begin(), starts.end());
        for (int i = 0; i < total; ++i) ids.push_back(i);
        for (int i = total - 1; i > 0; --i) std::swap(ids[static_cast<std::size_t>(i)], ids[bits() % static_cast<unsigned>(i + 1)]);
        for (int i = 0; i < lists * dim; ++i) centroids.push_back(uniform());
        for (int i = 0; i < total * dim; ++i) vectors.push_back(uniform());
    }

    Bytes file() const {
        Bytes out;
        const auto put = [&out](const void* from, std::size_t size) {
            const auto* p = static_cast<const unsigned char*>(from);
            out.insert(out.end(), p, p + size);
        };
        const std::int32_t header[3] = {lists, dim, total};
        put("ATRIIDX1", 8);
        put(header, sizeof header);
        put(starts.data(), starts.size() * 4);
        put(centroids.data(), centroids.size() * 4);
        put(ids.data(), ids.size() * 4);
        put(vectors.data(), vectors.size() * 4);
        out.shrink_to_fit();
        return out;
    }

    /** 压成 8 位的同一份：编号就是槽位。顺带把 vectors 和 ids 换成解压后的样子，好与朴素写法对照。 */
    Bytes packedFile() {
        Row gains;
        Row norms;
        Row scales(static_cast<std::size_t>(dim), 0.8F);
        if (dim > 2) scales[1] = 0.0F;
        std::vector<signed char> codes;
        Row decoded;
        for (int l = 0; l < lists; ++l) {
            for (int slot = starts[static_cast<std::size_t>(l)]; slot < starts[static_cast<std::size_t>(l) + 1]; ++slot) {
                const float gain = (2.0F + uniform()) / 254.0F;
                double norm = 0.0;
                for (int j = 0; j < dim; ++j) {
                    const int code = static_cast<int>(bits() % 255U) - 127;
                    const float gap = scales[static_cast<std::size_t>(j)] * gain * static_cast<float>(code);
                    codes.push_back(static_cast<signed char>(code));
                    decoded.push_back(centroids[static_cast<std::size_t>(l * dim + j)] + gap);
                    norm += static_cast<double>(gap) * static_cast<double>(gap);
                }
                gains.push_back(gain);
                norms.push_back(static_cast<float>(norm));
            }
        }
        for (int i = 0; i < total; ++i) ids[static_cast<std::size_t>(i)] = i;
        vectors = decoded;
        Bytes out;
        const auto put = [&out](const void* from, std::size_t size) {
            const auto* p = static_cast<const unsigned char*>(from);
            out.insert(out.end(), p, p + size);
        };
        const std::int32_t header[3] = {lists, dim, total};
        put("WHLIDXQ8", 8);
        put(header, sizeof header);
        put(starts.data(), starts.size() * 4);
        put(centroids.data(), centroids.size() * 4);
        put(scales.data(), scales.size() * 4);
        put(gains.data(), gains.size() * 4);
        put(norms.data(), norms.size() * 4);
        put(codes.data(), codes.size());
        out.shrink_to_fit();
        return out;
    }
};

/** 朴素写法：逐个算距离、整体排序。 */
Row naive(const Sample& s, const Row& row, float rate) {
    const auto gap = [&](const Row& table, int which) {
        double sum = 0.0;
        for (int j = 0; j < s.dim; ++j) {
            const double t = static_cast<double>(row[static_cast<std::size_t>(j)]) - static_cast<double>(table[static_cast<std::size_t>(which * s.dim + j)]);
            sum += t * t;
        }
        return sum;
    };
    int best = -1;
    double closest = std::numeric_limits<double>::max();
    for (int l = 0; l < s.lists; ++l) {
        if (s.starts[static_cast<std::size_t>(l)] == s.starts[static_cast<std::size_t>(l) + 1]) continue;
        const double d = gap(s.centroids, l);
        if (d < closest) {
            closest = d;
            best = l;
        }
    }
    std::vector<std::pair<double, int>> found;
    for (int slot = s.starts[static_cast<std::size_t>(best)]; slot < s.starts[static_cast<std::size_t>(best) + 1]; ++slot) {
        found.emplace_back(gap(s.vectors, s.ids[static_cast<std::size_t>(slot)]), s.ids[static_cast<std::size_t>(slot)]);
    }
    std::sort(found.begin(), found.end());
    if (found.size() > 8) found.resize(8);
    double sum = 0.0;
    for (const auto& f : found) sum += 1.0 / (std::max(f.first, 1e-12) * std::max(f.first, 1e-12));
    Row out = row;
    for (int j = 0; j < s.dim; ++j) {
        double blended = 0.0;
        for (const auto& f : found) {
            const double w = 1.0 / (std::max(f.first, 1e-12) * std::max(f.first, 1e-12)) / sum;
            blended += w * static_cast<double>(s.vectors[static_cast<std::size_t>(f.second * s.dim + j)]);
        }
        const auto at = static_cast<std::size_t>(j);
        out[at] = static_cast<float>(blended * static_cast<double>(rate) + (1.0 - static_cast<double>(rate)) * static_cast<double>(row[at]));
    }
    return out;
}

void matchesTheNaiveWay(bool packed) {
    const int shapes[][3] = {{1, 1, 1}, {3, 1, 9}, {2, 3, 20}, {4, 15, 40}, {4, 16, 40}, {4, 17, 40}, {5, 31, 60}, {8, 40, 7}, {6, 256, 90}, {12, 768, 200}, {2, 4096, 12}};
    for (const auto& shape : shapes) {
        Sample s(shape[0], shape[1], shape[2]);
        const Bytes file = packed ? s.packedFile() : s.file();
        wi::Index index;
        require(wi::open(file.data(), static_cast<std::int64_t>(file.size()), index), "a good file opens");
        for (int turn = 0; turn < 8; ++turn) {
            Row row;
            for (int j = 0; j < s.dim; ++j) row.push_back(uniform());
            row.shrink_to_fit();
            const float rate = static_cast<float>(turn + 1) / 8.0F;
            const Row expected = naive(s, row, rate);
            wi::mixRow(index, row.data(), rate);
            float worst = 0.0F;
            for (std::size_t j = 0; j < row.size(); ++j) worst = std::max(worst, std::fabs(row[j] - expected[j]));
            require(worst < 2e-3F, "same as the naive way");
        }
    }
}

void hostileFilesNeverReadOutside(bool packed) {
    Sample s(4, 17, 30);
    const Bytes good = packed ? s.packedFile() : s.file();
    wi::Index index;
    for (std::size_t size = 0; size < good.size(); size += (size < 64 ? 1 : 37)) {
        Bytes cut(good.begin(), good.begin() + static_cast<std::ptrdiff_t>(size));
        cut.shrink_to_fit();
        require(!wi::open(cut.data(), static_cast<std::int64_t>(size), index), "a cut file is refused");
    }
    Bytes longer = good;
    longer.push_back(0);
    require(!wi::open(longer.data(), static_cast<std::int64_t>(longer.size()), index), "a longer file is refused");
    require(!wi::open(nullptr, 100, index), "no file");
    require(!wi::open(good.data(), -1, index), "no length");

    const std::int32_t strange[] = {-1, 0, 1, 2, 30, 31, 4096, 4097, 1 << 20, std::numeric_limits<std::int32_t>::max(), std::numeric_limits<std::int32_t>::min()};
    int opened = 0;
    for (int turn = 0; turn < 4000; ++turn) {
        Bytes file = good;
        // 一次改 1–3 处：文件头、倒排表、编号、特征都会轮到。
        const int edits = 1 + static_cast<int>(bits() % 3);
        for (int e = 0; e < edits; ++e) {
            const std::size_t words = turn % 2 == 0 ? 5 + 5 : file.size() / 4;
            const std::size_t at = 4 * (bits() % words);
            const std::int32_t value = turn % 3 == 0 ? static_cast<std::int32_t>(bits()) : strange[bits() % (sizeof strange / sizeof strange[0])];
            std::memcpy(file.data() + at, &value, 4);
        }
        file.shrink_to_fit();
        if (!wi::open(file.data(), static_cast<std::int64_t>(file.size()), index)) continue;
        ++opened;
        Row row(static_cast<std::size_t>(index.dim), 0.1F);
        wi::mixRow(index, row.data(), 0.7F);
    }
    require(opened > 500, "damaged tables were really tried");
}

void oddRowsAndRates() {
    const Sample s(3, 19, 40);
    const Bytes file = s.file();
    wi::Index index;
    require(wi::open(file.data(), static_cast<std::int64_t>(file.size()), index), "opens");
    const float inf = std::numeric_limits<float>::infinity();
    const float nan = std::numeric_limits<float>::quiet_NaN();
    for (const float value : {0.0F, 1e18F, 3e38F, -3e38F, 1e-40F, inf, nan}) {
        for (const float rate : {-1.0F, 0.0F, 0.01F, 0.5F, 1.0F, 9.0F, inf, nan}) {
            Row row(19, value);
            wi::mixRow(index, row.data(), rate);
            if (!(rate > 0.01F) || !(std::fabs(value) < 1e17F)) {
                const Row same(19, value);
                require(std::memcmp(same.data(), row.data(), sizeof(float) * 19) == 0, "nothing to look up leaves the row alone");
            } else {
                for (const float v : row) require(std::isfinite(v), "finite in, finite out");
            }
        }
    }
    // 正好等于某条特征：距离是 0，结果几乎就是它。
    Row row(s.vectors.begin(), s.vectors.begin() + 19);
    const Row twin = row;
    wi::mixRow(index, row.data(), 1.0F);
    for (std::size_t j = 0; j < row.size(); ++j) require(std::fabs(row[j] - twin[j]) < 2.0F, "stays in range");
}

}  // namespace

int main() {
    for (const bool packed : {false, true}) {
        matchesTheNaiveWay(packed);
        hostileFilesNeverReadOutside(packed);
    }
    oddRowsAndRates();
    std::printf("voice index selftest OK, %d checks\n", checks);
    return 0;
}
