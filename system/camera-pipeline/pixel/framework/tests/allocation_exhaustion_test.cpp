// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
// Single TU intentionally includes production source so the existing private
// allocator can be placed at exhaustion without adding a runtime/test setter.
#include "TakuPixelCamera.cpp"
#include <cassert>
#include <iostream>

namespace taku::camera::ai {
AIBinder* createBridgeBinder() { static AIBinder binder; return &binder; }
bool requested() { return true; }
void invalidateCloudStream(int32_t, int32_t) {}
bool processYuv(const android_ycbcr&, uint32_t, uint32_t, int32_t, int32_t, int32_t, bool) {
    assert(false && "Exhausted producer must not admit any frame"); return false;
}
}

int main() {
    using namespace android;
    using namespace android::taku_pixel;
    gNextProducer.store(uint64_t(INT32_MAX), std::memory_order_relaxed);
    auto session = std::make_shared<Session>(); session->configure(true);
    taku::camera::pixel::StreamPolicy policy{640, 480, 35, 3, true, false, true, true};
    Stream last("us.zoom.videomeetings", "1", 0, policy, session);
    assert(last.allocationUsage(0x20003, 3) == 0x20033); // Last positive ID is valid once.
    assert(gNextProducer.load() == uint64_t(INT32_MAX) + 1);
    last.close();
    assert(last.allocationUsage(0x20003, 3) == 0x20003); // Same-revision reconnect fails closed.
    Stream exhausted("us.zoom.videomeetings", "1", 0, policy, session);
    assert(exhausted.allocationUsage(0x20003, 3) == 0x20003);
    assert(gNextProducer.load() == uint64_t(INT32_MAX) + 1); // Never wraps/reuses an ID.
    exhausted.resume(); session->complete();
    ANativeWindowBuffer buffer{new GraphicBuffer};
    sp<Fence> fence = new Fence(-1), result = fence;
    assert(exhausted.process(&buffer, fence, &result, true));
    assert(buffer.graphic->locks == 0);
    std::cout << "Pixel actual allocation: producer exhaustion fails closed without queue admission\n";
}
