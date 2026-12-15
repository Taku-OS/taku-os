// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
#pragma once

#include <cstdint>
#include <limits>
#include <string_view>

namespace taku::camera::pixel {

inline constexpr uint64_t kProtectedUsage = 0x4000;
inline constexpr int32_t kRgba8888 = 1;
inline constexpr int32_t kImplementationDefined = 0x22;
inline constexpr int32_t kYuv420888 = 0x23;
inline constexpr int32_t kYv12 = 0x32315659;
inline constexpr uint32_t kMaxWidth = 1280, kMaxHeight = 960;

// Obtain these facts from CameraService's authenticated client and actual stream/session.
// A package name or true flag supplied through an app Intent is not authentication.
struct StreamPolicy {
    uint32_t width;
    uint32_t height;
    int32_t format;
    uint64_t usage;
    bool output;
    bool normalSession;
    bool standardDynamicRange;
    bool internalCamera;
};

inline bool trustedClient(std::string_view package) {
    return package == "org.taku.tryon" || package == "org.taku.tryon.dev" ||
           package == "us.zoom.videomeetings" || package == "com.whatsapp" ||
           package == "com.google.android.apps.tachyon";
}

// Pixel's framework camera identity is canonical decimal. Reject synthetic IDs,
// aliases, signs, whitespace and overflow rather than guessing physical identity.
inline bool parseCameraId(std::string_view cameraId, int32_t* output) {
    if (!output || cameraId.empty() || cameraId.size() > 10 ||
        (cameraId.size() > 1 && cameraId.front() == '0')) return false;
    uint32_t value = 0;
    for (char digit : cameraId) {
        if (digit < '0' || digit > '9') return false;
        const uint32_t next = static_cast<uint32_t>(digit - '0');
        if (value > (uint32_t(std::numeric_limits<int32_t>::max()) - next) / 10) return false;
        value = value * 10 + next;
    }
    *output = static_cast<int32_t>(value);
    return true;
}

inline bool yuvCandidate(int32_t format) {
    // IMPLEMENTATION_DEFINED is only a candidate. Its mapper must expose a valid
    // 8-bit YCbCr layout; opaque, compressed and ten-bit buffers must pass through.
    return format == kYuv420888 || format == kYv12 || format == kImplementationDefined;
}

inline bool eligibleStream(std::string_view package, std::string_view cameraId,
                           const StreamPolicy& stream) {
    int32_t identity = -1;
    return trustedClient(package) && parseCameraId(cameraId, &identity) &&
           stream.internalCamera && stream.output && stream.normalSession &&
           stream.standardDynamicRange && !(stream.usage & kProtectedUsage) &&
           stream.width > 0 && stream.height > 0 && stream.width <= kMaxWidth &&
           stream.height <= kMaxHeight && !(stream.width & 1) && !(stream.height & 1) &&
           (yuvCandidate(stream.format) || stream.format == kRgba8888);
}
}  // namespace taku::camera::pixel
