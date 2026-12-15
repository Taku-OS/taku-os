// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
#pragma once

#include <cstddef>
#include <cstdint>
#include <limits>

namespace taku::camera::ai::layout {

// Mapper-owned planes. This describes scalar geometry, never owns or unlocks a buffer.
struct YuvLayout {
    void* y;
    void* cb;
    void* cr;
    size_t ystride;
    size_t cstride;
    size_t chromaStep;
};
struct Span { uintptr_t begin, end; };

inline bool planeSpan(const void* data, size_t rowStride, size_t columns, size_t rows,
                      size_t step, Span* out) {
    constexpr size_t maximum = std::numeric_limits<size_t>::max();
    if (!data || !out || !columns || !rows || !step || rowStride > (1u << 24) ||
        columns - 1 > (maximum - 1) / step) return false;
    const size_t rowBytes = (columns - 1) * step + 1;
    if (rowStride < rowBytes || rows - 1 > (maximum - rowBytes) / rowStride) return false;
    const size_t bytes = (rows - 1) * rowStride + rowBytes;
    const auto begin = reinterpret_cast<uintptr_t>(data);
    if (bytes > UINTPTR_MAX - begin) return false;
    *out = {begin, begin + bytes};
    return true;
}

inline bool overlaps(const Span& a, const Span& b) {
    return a.begin < b.end && b.begin < a.end;
}

// Same accepted geometry as the frozen ranchu validReplacementYuv validator:
// planar I420/YV12, or interleaved NV12/NV21 with adjacent U and V bytes.
// Successful mapper locking must independently guarantee allocation capacities.
inline bool validYuvLayout(const YuvLayout& layout, uint32_t width, uint32_t height) {
    if (!width || !height || width > 8192 || height > 8192 ||
        (layout.chromaStep != 1 && layout.chromaStep != 2)) return false;
    const size_t cw = (width + 1u) / 2, ch = (height + 1u) / 2;
    Span y{}, u{}, v{};
    if (!planeSpan(layout.y, layout.ystride, width, height, 1, &y) ||
        !planeSpan(layout.cb, layout.cstride, cw, ch, layout.chromaStep, &u) ||
        !planeSpan(layout.cr, layout.cstride, cw, ch, layout.chromaStep, &v) ||
        overlaps(y, u) || overlaps(y, v)) return false;
    if (layout.chromaStep == 1) return !overlaps(u, v);
    return (u.begin < v.begin ? v.begin - u.begin : u.begin - v.begin) == 1 &&
           layout.cstride >= cw * 2;
}

inline bool validRgbaLayout(const void* data, size_t strideBytes, size_t capacityBytes,
                           uint32_t width, uint32_t height) {
    if (!width || !height || width > 8192 || height > 8192) return false;
    Span storage{};
    return planeSpan(data, strideBytes, size_t(width) * 4, height, 1, &storage) &&
           storage.end - storage.begin <= capacityBytes;
}
}  // namespace taku::camera::ai::layout
