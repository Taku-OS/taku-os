// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
#pragma once

#include <android/binder_ibinder.h>
#include <system/graphics.h>
#include <cstddef>
#include <cstdint>

namespace taku::camera::ai {

// The framework Pixel adapter uses a platform property; the existing vendor HAL
// build keeps its exact property name unless explicitly compiled otherwise.
#ifndef TAKU_AI_PROPERTY_NAME
#define TAKU_AI_PROPERTY_NAME "vendor.taku.camera.ai"
#endif
inline constexpr const char* kAiPropertyName = TAKU_AI_PROPERTY_NAME;

// P0 development transport. The attached processor runs as app_process UID 0
// in a dedicated enforcing development domain, verified against binary policy.
inline constexpr int32_t kProtocolVersion = 1;
inline constexpr int32_t kSlots = 3;
inline constexpr int32_t kMaxWidth = 1280;
inline constexpr int32_t kMaxHeight = 720;
inline constexpr int32_t kFrameBytes = kMaxWidth * kMaxHeight * 4;
inline constexpr int32_t kPoolBytes = kSlots * 2 * kFrameBytes;
// Version 2 includes the development camera's default 4:3 still-photo size.
// Version 1 processors keep their original pool layout and 720p bound.
inline constexpr int32_t kStillProtocolVersion = 2;
inline constexpr int32_t kStillMaxHeight = 960;
inline constexpr int32_t kStillFrameBytes = kMaxWidth * kStillMaxHeight * 4;
inline constexpr int32_t kStillPoolBytes = kSlots * 2 * kStillFrameBytes;
// Completion status 4 is a cloud try-on output, followed by an int64 hard
// freshness deadline on CLOCK_MONOTONIC. Status 0 keeps the legacy wire shape
// and never enables continuity caching for ordinary background/LUT effects.
inline constexpr int32_t kCloudAppliedStatus = 4;
// Two independent preview/encoder streams, allocated once at attach. Total
// native RGBA continuity storage is <=9,830,400 B (v2), <=7,372,800 B (v1).
inline constexpr int32_t kCloudCacheSlots = 2;
inline constexpr int32_t kCloudMaxCacheBytes = kCloudCacheSlots * kStillFrameBytes;
inline constexpr int64_t kCloudHoldNs = 1000000000;
inline constexpr int64_t kCloudCopyBudgetNs = 5000000;
inline constexpr int64_t kDeadlineNs = 65000000;
// Only explicitly marked JPEG staging on a v2 connection gets the still budget.
// Preview/video and every legacy v1 call retain the original 65 ms deadline.
inline constexpr int64_t kStillDeadlineNs = 250000000;
inline constexpr const char* kBridgeDescriptor = "org.taku.camera.effect.IBridge";
inline constexpr const char* kProcessorDescriptor = "org.taku.camera.effect.IProcessor";
inline constexpr const char* kProcessorSid = "u:r:taku_camera_effect:s0";

// Returns one strong reference, retained by the provider's extension.
AIBinder* createBridgeBinder();
bool requested();
void invalidateCloudContinuity();
// Retire only this producer's cache. Does not initialize the bridge or affect
// a different camera/stream; late completions retain their old cache segment.
void invalidateCloudStream(int32_t cameraId, int32_t streamId);
bool processYuv(const android_ycbcr&, uint32_t width, uint32_t height,
                int32_t cameraId, int32_t frameNumber, int32_t streamId, bool stillJpeg = false);
void logJpegBypass(uint32_t width, uint32_t height,
                   int32_t cameraId, int32_t frameNumber, int32_t streamId);
bool processRgba(void*, size_t strideBytes, size_t capacityBytes,
                 uint32_t width, uint32_t height,
                 int32_t cameraId, int32_t frameNumber, int32_t streamId);

}  // namespace taku::camera::ai
