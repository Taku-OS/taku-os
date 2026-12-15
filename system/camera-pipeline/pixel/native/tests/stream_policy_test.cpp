// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
#include "TakuPixelStreamPolicy.h"
#include "TakuYuvLayout.h"

#include <array>
#include <cassert>
#include <cstdio>
#include <cstring>
#include <limits>
#include <string>

using namespace taku::camera::pixel;
namespace geometry = taku::camera::ai::layout;
static unsigned checks;
static void check(bool condition) { ++checks; assert(condition); }

int main() {
    StreamPolicy valid{640, 480, kYuv420888, 0, true, true, true, true};
    for (const auto* package : {"org.taku.tryon", "org.taku.tryon.dev", "us.zoom.videomeetings",
                                "com.whatsapp", "com.google.android.apps.tachyon"}) {
        check(trustedClient(package)); check(eligibleStream(package, "1", valid));
    }
    for (const auto* package : {"", "com.example", "com.whatsapp.evil", "us.zoom.videomeetings ",
                                "ORG.TAKU.TRYON", "org.taku.tryon\n", "org.taku.tryon/Camera"})
        check(!eligibleStream(package, "1", valid));
    const std::string embedded("org.taku.tryon\0evil", 18);
    check(!trustedClient(embedded));
    int32_t camera = -1;
    check(parseCameraId("0", &camera) && camera == 0);
    check(parseCameraId("2147483647", &camera) && camera == INT32_MAX);
    for (const auto* identity : {"", "01", "-1", "+1", "1 ", " 1", "camera1", "1/0", "2147483648", "99999999999"}) {
        camera = 99;
        check(!parseCameraId(identity, &camera) && camera == 99);
        check(!eligibleStream("org.taku.tryon", identity, valid));
    }
    check(!parseCameraId("1", nullptr));
    for (int32_t format : {kRgba8888, kYuv420888, kYv12, kImplementationDefined}) {
        auto policy = valid; policy.format = format;
        check(eligibleStream("us.zoom.videomeetings", "1", policy));
    }
    for (int32_t format : {0, 4, 0x21, 0x25, 0x36, -1}) {
        auto policy = valid; policy.format = format;
        check(!eligibleStream("us.zoom.videomeetings", "1", policy));
    }
    for (int flag = 0; flag < 4; ++flag) {
        auto policy = valid;
        if (flag == 0) policy.output = false;
        if (flag == 1) policy.normalSession = false;
        if (flag == 2) policy.standardDynamicRange = false;
        if (flag == 3) policy.internalCamera = false;
        check(!eligibleStream("us.zoom.videomeetings", "1", policy));
    }
    auto policy = valid; policy.usage = kProtectedUsage | 0x100;
    check(!eligibleStream("us.zoom.videomeetings", "1", policy));
    for (auto dimensions : {std::array<uint32_t, 2>{0,480}, {640,0}, {641,480}, {640,481},
                             {1282,720}, {1280,962}, {1920,1080}, {720,1280}}) {
        policy = valid; policy.width = dimensions[0]; policy.height = dimensions[1];
        check(!eligibleStream("us.zoom.videomeetings", "1", policy));
    }
    policy = valid; policy.width = 1280; policy.height = 960;
    check(eligibleStream("us.zoom.videomeetings", "1", policy));

    std::array<uint8_t, 512> storage{};
    geometry::YuvLayout planar{storage.data(), storage.data()+160, storage.data()+240, 16, 8, 1};
    check(geometry::validYuvLayout(planar, 12, 8));
    auto nv12 = planar; nv12.cr = static_cast<uint8_t*>(nv12.cb)+1; nv12.chromaStep = 2; nv12.cstride = 16;
    check(geometry::validYuvLayout(nv12, 12, 8));
    auto nv21 = nv12; std::swap(nv21.cb, nv21.cr);
    check(geometry::validYuvLayout(nv21, 12, 8));
    for (int variant = 0; variant < 8; ++variant) {
        auto bad = planar;
        if (variant == 0) bad.y = nullptr;
        if (variant == 1) bad.cb = bad.y;
        if (variant == 2) bad.cr = bad.cb;
        if (variant == 3) bad.ystride = 11;
        if (variant == 4) bad.cstride = 5;
        if (variant == 5) bad.chromaStep = 4;
        if (variant == 6) bad.ystride = (1u << 24) + 1;
        if (variant == 7) bad.cr = reinterpret_cast<void*>(UINTPTR_MAX-1);
        check(!geometry::validYuvLayout(bad, 12, 8));
    }
    auto disjoint = nv12; disjoint.cr = static_cast<uint8_t*>(disjoint.cb)+3;
    check(!geometry::validYuvLayout(disjoint, 12, 8));
    geometry::Span span{};
    check(!geometry::planeSpan(storage.data(), 16, SIZE_MAX, 2, 4, &span));
    check(!geometry::planeSpan(storage.data(), 16, 4, SIZE_MAX, 1, &span));
    check(!geometry::planeSpan(storage.data(), 16, 4, 4, 1, nullptr));
    check(geometry::validRgbaLayout(storage.data(), 20, 76, 4, 4));
    check(!geometry::validRgbaLayout(storage.data(), 20, 75, 4, 4));
    check(!geometry::validRgbaLayout(storage.data(), 15, 76, 4, 4));
    check(!geometry::validRgbaLayout(nullptr, 20, 76, 4, 4));

    std::printf("Pixel stream/YUV policy: %u checks passed; ASan/UBSan; no Android/device/model\n", checks);
}
