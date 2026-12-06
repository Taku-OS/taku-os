// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
#pragma once

#include <binder/IBinder.h>
#include <ui/Fence.h>
#include <utils/StrongPointer.h>
#include <cstdint>
#include <mutex>
#include <memory>
#include <string>
#include "TakuPixelStreamPolicy.h"
#include "TakuPixelFrameAdapter.h"

struct ANativeWindowBuffer;

namespace android::taku_pixel {

bool profileEnabled();
void attachBridge(const sp<IBinder>& cameraService);
void writeStatus(int fd);

// One configured, attributed framework stream. Opaque bridge IDs are never
// reused in this cameraserver process, even when Camera3Device reuses mId.
class Stream {
public:
    Stream(std::string package, std::string cameraId, int originalStreamId,
           taku::camera::pixel::StreamPolicy policy, std::shared_ptr<Session> session);
    ~Stream();
    Stream(const Stream&) = delete;
    Stream& operator=(const Stream&) = delete;
    void resume(); // only after framework queue configuration successfully completes
    void close();
    uint64_t consumerUsage(uint64_t usage);
    uint64_t allocationUsage(uint64_t producerUsage, uint64_t actualConsumerUsage);
    bool process(ANativeWindowBuffer* buffer, const sp<Fence>& halFence,
                 sp<Fence>* finalFence, bool compatibleStream);
private:
    void closeLocked();
    void observeSessionLocked(const Session::View& session);
    bool eligibleLocked(uint64_t usage) const;
    std::mutex mMutex;
    const std::string mPackage, mCameraId;
    const int mOriginalStreamId;
    taku::camera::pixel::StreamPolicy mPolicy;
    const std::shared_ptr<Session> mSession;
    uint64_t mRevision = 0;
    bool mQueueReady = false;
    int32_t mCamera = -1, mProducer = -1, mSequence = 0;
};

}  // namespace android::taku_pixel
