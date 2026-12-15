// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
// Test doubles for scalar Android APIs. No gralloc/driver/real Binder behavior is claimed.
#pragma once
#include <cstdint>
#include <cstddef>
#include <memory>
#include <string>
#include <utility>
#include <vector>

struct AIBinder { bool ndkLocal = true; };
struct native_handle_t {};
struct android_ycbcr {
    void *y = nullptr, *cb = nullptr, *cr = nullptr;
    size_t ystride = 0, cstride = 0, chroma_step = 0;
};
constexpr int HAL_PIXEL_FORMAT_YCbCr_420_888 = 35;
constexpr int HAL_PIXEL_FORMAT_YV12 = 0x32315659;
constexpr int HAL_PIXEL_FORMAT_IMPLEMENTATION_DEFINED = 34;
constexpr uint64_t GRALLOC_USAGE_SW_READ_OFTEN = 3;
constexpr uint64_t GRALLOC_USAGE_SW_WRITE_OFTEN = 0x30;
constexpr uint64_t GRALLOC_USAGE_SW_READ_MASK = 0xf;
constexpr uint64_t GRALLOC_USAGE_SW_WRITE_MASK = 0xf0;
constexpr uint64_t GRALLOC_USAGE_PROTECTED = 0x4000;
constexpr int STATUS_OK = 0;

namespace android {
constexpr int OK = 0;
using status_t = int;
template <class T> class sp {
    std::shared_ptr<T> p;
public:
    sp() = default;
    sp(T* value) : p(value) {}
    sp& operator=(T* value) { p.reset(value); return *this; }
    T* get() const { return p.get(); }
    T* operator->() const { return p.get(); }
    bool operator!=(const sp& other) const { return p != other.p; }
    explicit operator bool() const { return bool(p); }
};
class BBinder;
class IBinder {
public:
    virtual ~IBinder() = default;
    virtual BBinder* localBinder() { return nullptr; }
};
class BBinder : public IBinder {
    sp<IBinder> extension;
public:
    bool parceled = false;
    int sets = 0;
    BBinder* localBinder() override { return this; }
    bool wasParceled() { return parceled; }
    sp<IBinder> getExtension() { return extension; }
    void setExtension(const sp<IBinder>& value) { ++sets; extension = value; }
};
class Fence {
public:
    static inline bool mergeFails = false;
    static inline bool dupFails = false;
    static inline int waitedFd = -1;
    static inline int waitedTimeoutMs = 0;
    static inline int waitError = 0;
    static inline int nextFd = 100;
    int fd; bool signalled;
    explicit Fence(int value, bool ready = true) : fd(value), signalled(ready) {}
    int get() const { return fd; }
    int dup() const { return fd < 0 || dupFails ? -1 : nextFd++; }
    int wait(int timeout) {
        if (timeout == 0) return signalled ? OK : -1;
        waitedTimeoutMs = timeout;
        waitedFd = fd;
        if (waitError != OK) return waitError;
        signalled = true;
        return OK;
    }
    static sp<Fence> merge(const char*, const sp<Fence>& hal, const sp<Fence>& cpu) {
        if (mergeFails) return {};
        return new Fence(nextFd++, hal->signalled && cpu->signalled);
    }
};
class GraphicBuffer;
}
struct ANativeWindowBuffer { android::sp<android::GraphicBuffer> graphic; };
namespace android {
class GraphicBuffer {
public:
    uint32_t width = 640, height = 480, layers = 1;
    int format = 35, lockStatus = 0, unlockStatus = 0, unlockFd = 23;
    uint64_t usage = 0x33;
    int locks = 0, unlocks = 0, receivedFence = -2;
    std::vector<uint8_t> y = std::vector<uint8_t>(640 * 480);
    std::vector<uint8_t> u = std::vector<uint8_t>(320 * 240);
    std::vector<uint8_t> v = std::vector<uint8_t>(320 * 240);
    bool badLayout = false;
    native_handle_t storage;
    native_handle_t* handle = &storage;
    static sp<GraphicBuffer> from(ANativeWindowBuffer* buffer) { return buffer->graphic; }
    uint32_t getWidth() const { return width; }
    uint32_t getHeight() const { return height; }
    uint32_t getLayerCount() const { return layers; }
    int getPixelFormat() const { return format; }
    uint64_t getUsage() const { return usage; }
    int lockAsyncYCbCr(uint64_t, android_ycbcr* output, int fence) {
        ++locks; receivedFence = fence;
        *output = {y.data(), badLayout ? y.data() : u.data(), v.data(), 640, 320, 1};
        return lockStatus;
    }
    int unlockAsync(int* fence) { ++unlocks; *fence = unlockFd; return unlockStatus; }
};
namespace base {
inline bool selected = true, on = true;
inline std::string GetProperty(const std::string& name, const std::string& fallback) {
    if (name == "ro.taku.camera.bridge") return selected ? "pixel9-framework-v1" : "";
    if (name == "sys.taku.camera.ai") return on ? "1" : "0";
    return fallback;
}
}
template <class... Args> inline void testLog(Args&&...) {}
}
namespace ndk {
class SpAIBinder {
    AIBinder* p;
public:
    explicit SpAIBinder(AIBinder* value) : p(value) {}
    AIBinder* get() const { return p; }
};
}
inline AIBinder* AIBinder_fromPlatformBinder(const android::sp<android::IBinder>&) {
    static AIBinder binder{false}; return &binder;
}
inline android::sp<android::IBinder> AIBinder_toPlatformBinder(AIBinder*) {
    return new android::BBinder;
}
inline int gNdkExtensionAttempts = 0;
inline int AIBinder_setExtension(AIBinder* parent, AIBinder*) {
    ++gNdkExtensionAttempts;
    // Actual libbinder_ndk rejects C++ BBinder wrappers because asABBinder is null.
    return parent->ndkLocal ? STATUS_OK : -38;
}
#define ALOGI(...) android::testLog(__VA_ARGS__)
#define ALOGE(...) android::testLog(__VA_ARGS__)
#define ALOGV(...) android::testLog(__VA_ARGS__)
