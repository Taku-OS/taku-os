// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
#define LOG_TAG "TakuPixelCamera"
#include "TakuPixelCamera.h"
#include "TakuPixelFrameAdapter.h"
#include "TakuAiBridge.h"
#include "TakuYuvLayout.h"

#include <android-base/properties.h>
#include <android/binder_ibinder.h>
#include <android/binder_ibinder_platform.h>
#include <android/binder_libbinder.h>
#include <android/binder_auto_utils.h>
#include <binder/Binder.h>
#include <cutils/native_handle.h>
#include <system/graphics.h>
#include <ui/GraphicBuffer.h>
#include <ui/GraphicBufferMapper.h>
#include <utils/Log.h>
#include <atomic>
#include <climits>
#include <cstdio>
#include <utility>
#include <unistd.h>

namespace android::taku_pixel {
namespace {
std::atomic<bool> gAttached{false};
std::atomic<uint64_t> gNextProducer{1};
FrameDiagnostics gFrameDiagnostics;
constexpr uint64_t kCpuUsage = GRALLOC_USAGE_SW_READ_OFTEN | GRALLOC_USAGE_SW_WRITE_OFTEN;
constexpr const char* kProfile = "pixel9-framework-v1";
constexpr const char* kUpstream = "937eb9047ec2f88620f1f6a4d9e407f6c869d91a";

int32_t allocateProducer() {
    // Never wrap into a previous source identity. Exhaustion disables new streams.
    uint64_t value = gNextProducer.load(std::memory_order_relaxed);
    while (value <= INT32_MAX) {
        if (gNextProducer.compare_exchange_weak(value, value + 1, std::memory_order_relaxed))
            return static_cast<int32_t>(value);
    }
    return -1;
}

class BufferOps {
public:
    BufferOps(ANativeWindowBuffer* buffer, const sp<Fence>& hal, sp<Fence>* result,
              uint32_t width, uint32_t height, bool eligible)
        : mBuffer(GraphicBuffer::from(buffer)), mHal(hal), mResult(result),
          mWidth(width), mHeight(height), mEligible(eligible) {}
    bool eligible() const {
        // Keep the original short-circuit order. Only buffer-shape/usage
        // rejections sample metadata, after a real buffer and handle are known.
        if (!mEligible) return reject(FrameGate::PolicyIneligible);
        if (!mResult) return reject(FrameGate::MissingResultFence);
        if (!mHal) return reject(FrameGate::MissingHalFence);
        if (!mBuffer) return reject(FrameGate::MissingGraphicBuffer);
        if (!mBuffer->handle) return reject(FrameGate::MissingBufferHandle);
        if (mBuffer->getWidth() != mWidth) return reject(FrameGate::WidthMismatch, true);
        if (mBuffer->getHeight() != mHeight) return reject(FrameGate::HeightMismatch, true);
        if (mBuffer->getLayerCount() != 1) return reject(FrameGate::LayerCountMismatch, true);
        if (mBuffer->getPixelFormat() != HAL_PIXEL_FORMAT_YCbCr_420_888 &&
                mBuffer->getPixelFormat() != HAL_PIXEL_FORMAT_YV12 &&
                mBuffer->getPixelFormat() != HAL_PIXEL_FORMAT_IMPLEMENTATION_DEFINED)
            return reject(FrameGate::UnsupportedFormat, true);
        if ((mBuffer->getUsage() & GRALLOC_USAGE_PROTECTED) != 0)
            return reject(FrameGate::ProtectedUsage, true);
        if ((mBuffer->getUsage() & GRALLOC_USAGE_SW_READ_MASK) == 0)
            return reject(FrameGate::CpuReadMissing, true);
        if ((mBuffer->getUsage() & GRALLOC_USAGE_SW_WRITE_MASK) == 0)
            return reject(FrameGate::CpuWriteMissing, true);
        return true;
    }
    bool enabled() const { return taku::camera::ai::requested(); }
    bool fenceReady() const { return mHal->get() < 0 || mHal->wait(0) == OK; }
    bool lock() {
        // The HAL fence is already signalled. Pass -1: never consume its FD.
        return mBuffer->lockAsyncYCbCr(kCpuUsage, &planes, -1) == OK;
    }
    bool layoutValid() const {
        return taku::camera::ai::layout::validYuvLayout(
                {planes.y, planes.cb, planes.cr, planes.ystride, planes.cstride,
                 planes.chroma_step}, mWidth, mHeight);
    }
    bool unlock() {
        int fd = -1;
        status_t status = mBuffer->unlockAsync(&fd);
        // Fence owns the returned FD on success and failure. No unlock fence is discarded.
        mCpu = new Fence(fd);
        return status == OK;
    }
    bool publishFence() {
        if (!mCpu || mCpu->get() < 0) { *mResult = mHal; return true; }
        sp<Fence> merged = Fence::merge("TakuPixelEffect", mHal, mCpu);
        // A failed merge cannot drop an outstanding CPU fence. The HAL fence
        // was proven signalled before lock, so forwarding CPU alone is sufficient.
        *mResult = merged && merged->get() >= 0 ? merged : mCpu;
        return true;
    }
    android_ycbcr planes{};
private:
    bool reject(FrameGate gate, bool sample = false) const {
        gFrameDiagnostics.note(gate);
        if (sample) gFrameDiagnostics.rejectBuffer(mBuffer->getWidth(), mBuffer->getHeight(),
                mBuffer->getLayerCount(), mBuffer->getPixelFormat(), mBuffer->getUsage());
        return false;
    }
    sp<GraphicBuffer> mBuffer;
    sp<Fence> mHal, mCpu;
    sp<Fence>* mResult;
    uint32_t mWidth, mHeight;
    bool mEligible;
};
}  // namespace

bool profileEnabled() {
    return android::base::GetProperty("ro.taku.camera.bridge", "") == kProfile;
}

void attachBridge(const sp<IBinder>& cameraService) {
    gAttached.store(false, std::memory_order_release);
    if (!profileEnabled() || !cameraService) return;
    // CameraService is a C++ BBinder, not an NDK ABBinder. The NDK
    // AIBinder_setExtension API rejects a converted C++ BBinder.
    BBinder* local = cameraService->localBinder();
    if (!local || local->wasParceled() || local->getExtension()) {
        ALOGE("Pixel bridge requires the unpublished original CameraService with no existing extension");
        return;
    }
    ndk::SpAIBinder effect(taku::camera::ai::createBridgeBinder());
    if (!effect.get()) return;
    sp<IBinder> extension = AIBinder_toPlatformBinder(effect.get());
    if (!extension) return;
    // BBinder retains the strong platform extension after the temporary NDK
    // wrapper is released. This executes from onFirstRef before media.camera publish.
    local->setExtension(extension);
    const bool attached = local->getExtension().get() == extension.get();
    gAttached.store(attached, std::memory_order_release);
    if (!attached) ALOGE("Pixel camera bridge extension failed; effects unavailable");
}

void writeStatus(int fd) {
    const bool profile = profileEnabled();
    const bool enabled = android::base::GetProperty("sys.taku.camera.ai", "0") == "1";
    dprintf(fd, "{\"schema\":\"taku.pixel-camera-status.v1\",\"profile\":\"%s\","
            "\"frameworkCommit\":\"%s\",\"bridgeProtocolVersion\":2,"
            "\"cameraserverUid\":%u,\"bridgeAttached\":%s,\"effectsEnabled\":%s,"
            "\"maxWidth\":1280,\"maxHeight\":960,\"sensorRotationVerified\":false,"
            "\"frameDiagnostics\":{\"schemaVersion\":1,\"cumulative\":true",
            profile ? kProfile : "disabled", kUpstream, unsigned(getuid()),
            profile && gAttached.load(std::memory_order_acquire) ? "true" : "false",
            enabled ? "true" : "false");
    for (size_t index = 0; index < static_cast<size_t>(FrameGate::Count); ++index) {
        dprintf(fd, ",\"%s\":%llu", kFrameGateNames[index],
                static_cast<unsigned long long>(gFrameDiagnostics.count(static_cast<FrameGate>(index))));
    }
    const auto sample = gFrameDiagnostics.rejectedBuffer();
    dprintf(fd, ",\"lastRejectedBuffer\":{\"available\":%s,\"observed\":%s,"
            "\"width\":%u,\"height\":%u,\"layers\":%u,\"format\":%d,\"usageHex\":\"0x%llx\"}}}\n",
            sample.available ? "true" : "false", sample.observed ? "true" : "false",
            sample.width, sample.height, sample.layers, sample.format,
            static_cast<unsigned long long>(sample.usage));
}

Stream::Stream(std::string package, std::string cameraId, int originalStreamId,
        taku::camera::pixel::StreamPolicy policy, std::shared_ptr<Session> session)
    : mPackage(std::move(package)), mCameraId(std::move(cameraId)),
      mOriginalStreamId(originalStreamId), mPolicy(policy), mSession(std::move(session)) {
    taku::camera::pixel::parseCameraId(mCameraId, &mCamera);
    mPolicy.normalSession = false; // actual session configuration must explicitly set this
}
Stream::~Stream() { close(); }
bool Stream::eligibleLocked(uint64_t usage) const {
    auto policy = mPolicy; policy.usage = usage;
    // This adapter maps YCbCr only. The shared policy also serves other adapters
    // that support RGBA; do not change RGBA allocations in this framework path.
    return profileEnabled() && taku::camera::pixel::yuvCandidate(policy.format) &&
            taku::camera::pixel::eligibleStream(mPackage, mCameraId, policy);
}
void Stream::closeLocked() {
    if (mProducer >= 0) taku::camera::ai::invalidateCloudStream(mCamera, mProducer);
    mProducer = -1; mSequence = 0;
}
void Stream::observeSessionLocked(const Session::View& session) {
    if (mRevision == session.revision) return;
    closeLocked(); mRevision = session.revision; mPolicy.normalSession = session.normal;
    if (session.normal && eligibleLocked(mPolicy.usage)) mProducer = allocateProducer();
    if (mProducer >= 0) ALOGI("bridge producer=%d original_stream=%d camera=%d; adapter sequence is not sensor frame_number",
            mProducer, mOriginalStreamId, mCamera);
}
void Stream::close() {
    std::lock_guard lock(mMutex); mQueueReady = false; closeLocked();
}
void Stream::resume() {
    gFrameDiagnostics.note(FrameGate::ResumeEntered);
    if (!mSession) return;
    auto session = mSession->read();
    if (!session.lock.owns_lock()) return;
    std::lock_guard lock(mMutex);
    observeSessionLocked(session);
    if (!session.normal || !eligibleLocked(mPolicy.usage)) return;
    if (mProducer < 0) mProducer = allocateProducer();
    mQueueReady = mProducer >= 0;
    if (mQueueReady) gFrameDiagnostics.note(FrameGate::QueueResumed);
}
uint64_t Stream::consumerUsage(uint64_t usage) {
    if (!mSession) return usage;
    auto session = mSession->read();
    if (!session.lock.owns_lock()) return usage;
    std::lock_guard lock(mMutex);
    observeSessionLocked(session);
    // Request CPU-capable allocation before HAL negotiation. This does not force
    // unknown/protected/RAW/HDR/shared outputs into a supported layout.
    return mProducer >= 0 && eligibleLocked(usage) ? usage | kCpuUsage : usage;
}
uint64_t Stream::allocationUsage(uint64_t producerUsage, uint64_t actualConsumerUsage) {
    if (!mSession) return producerUsage;
    auto session = mSession->read();
    if (!session.lock.owns_lock()) return producerUsage;
    std::lock_guard lock(mMutex);
    observeSessionLocked(session);
    // The createStream policy and HAL producer flags cannot stand in for the
    // actual connected consumer. No side may wash out another's protected bit.
    if (!session.normal || !eligibleLocked(mPolicy.usage) ||
            !eligibleLocked(producerUsage) || !eligibleLocked(actualConsumerUsage))
        return producerUsage;
    // Same-session seamless queue reconnects close the previous producer. Allow
    // a new allocation identity, but never reopen the frame queue before resume.
    if (mProducer < 0) mProducer = allocateProducer();
    return mProducer >= 0 ? producerUsage | kCpuUsage : producerUsage;
}
bool Stream::process(ANativeWindowBuffer* buffer, const sp<Fence>& halFence,
        sp<Fence>* finalFence, bool compatibleStream) {
    gFrameDiagnostics.note(FrameGate::ProcessEntered);
    if (!mSession) { gFrameDiagnostics.note(FrameGate::SessionMissing); return true; }
    auto session = mSession->read();
    if (!session.lock.owns_lock()) { gFrameDiagnostics.note(FrameGate::SessionBusy); return true; }
    // No frame processing during incomplete HAL/queue configuration.
    if (!session.ready) { gFrameDiagnostics.note(FrameGate::SessionNotReady); return true; }
    std::unique_lock lock(mMutex, std::try_to_lock);
    if (!lock.owns_lock()) { gFrameDiagnostics.note(FrameGate::StreamBusy); return true; }
    // Close cannot be undone by a late frame.
    if (!mQueueReady) { gFrameDiagnostics.note(FrameGate::QueueNotReady); return true; }
    observeSessionLocked(session);
    if (mProducer < 0) { gFrameDiagnostics.note(FrameGate::ProducerUnavailable); return true; }
    if (!buffer) { gFrameDiagnostics.note(FrameGate::MissingNativeBuffer); return true; }
    if (!compatibleStream) { gFrameDiagnostics.note(FrameGate::IncompatibleStream); return true; }
    if (mSequence == INT32_MAX) {
        gFrameDiagnostics.note(FrameGate::SequenceExhausted); closeLocked(); return true;
    }
    BufferOps ops(buffer, halFence, finalFence, mPolicy.width, mPolicy.height,
            eligibleLocked(mPolicy.usage));
    return processMappedFrame(ops, [&] {
        // Adapter-local ordering, NOT sensor/request frame_number. Timestamp and
        // original Camera3 metadata remain unchanged throughout this operation.
        const int32_t sequence = ++mSequence;
        taku::camera::ai::processYuv(ops.planes, mPolicy.width, mPolicy.height,
                mCamera, sequence, mProducer);
    }, &gFrameDiagnostics);
}
}  // namespace android::taku_pixel
