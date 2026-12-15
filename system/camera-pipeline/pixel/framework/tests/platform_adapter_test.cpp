// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
#include "TakuPixelCamera.h"
#include "TakuAiBridge.h"
#include <cassert>
#include <cerrno>
#include <cinttypes>
#include <cstdio>
#include <cstring>
#include <functional>
#include <iostream>
#include <memory>
#include <utility>
#include <vector>

// The includes are extracted from the real fixed-upstream queue function by
// test_framework.py. Production Stream code supplies the policy/lifecycle gate.
struct WindowAllocationDouble {
    uint64_t usage = 0, consumerUsage = 3;
    int calls = 0, result = 0, queries = 0, queryResult = 0;
};
static int native_window_set_usage(WindowAllocationDouble* window, uint64_t usage) {
    ++window->calls; window->usage = usage; return window->result;
}
static int native_window_get_consumer_usage(WindowAllocationDouble* window, uint64_t* usage) {
    ++window->queries;
    if (window->queryResult == 0) *usage = window->consumerUsage;
    return window->queryResult;
}
struct QueueAllocationProbe {
    static constexpr int OK = android::OK;
    WindowAllocationDouble window;
    struct SurfaceRef {
        WindowAllocationDouble* pointer;
        WindowAllocationDouble* get() const { return pointer; }
    } mConsumer{&window};
    android::taku_pixel::Stream* mTakuPixelStream = nullptr;
    uint64_t mUsage = 0x20003;
    int mId = 0;
    int before() {
        android::status_t res;
#include "TakuQueueAllocationBefore.inc"
        return android::OK;
    }
    int configure() {
        android::status_t res;
#include "TakuQueueAllocation.inc"
        return android::OK;
    }
};

namespace flags {
constexpr bool return_buffers_outside_locks() { return true; }
}

// Run the actual patched fence branch and upstream cancel path together.
struct ReturnBufferProbe {
    static constexpr int OK = android::OK;
    static constexpr int NO_INIT = -19;
    static constexpr int STATE_CONFIGURED = 0;
    static constexpr int STATE_ABANDONED = 1;
    static constexpr int CAMERA_BUFFER_STATUS_OK = 0;
    static constexpr int CAMERA_BUFFER_STATUS_ERROR = 1;
    android::taku_pixel::Stream* mTakuPixelStream;
    bool mDropBuffers = false, mIsShared = false, mUseBufferManager = false;
    void* mPreviewFrameSpacer = nullptr;
    int mId = 0, released = 0, closedDuplicate = -1;
    int mState = STATE_CONFIGURED;
    android::sp<android::Fence> trackedFence;
    struct Lock {
        bool locked = false;
        void lock() { assert(!locked); locked = true; }
    } mLock;
    explicit ReturnBufferProbe(android::taku_pixel::Stream* stream) : mTakuPixelStream(stream) {}
    struct Listener { void onBufferReleased() { assert(false); } };
    Listener* mBufferProducerListener = nullptr;
    struct Window {
        int cancels = 0, cancelFence = -2, waitedFdAtCancel = -1;
        int cancelBuffer(Window* window, ANativeWindowBuffer*, int fence) {
            assert(window == this);
            ++cancels;
            cancelFence = fence;
            waitedFdAtCancel = android::Fence::waitedFd;
            return OK;
        }
    } window;
    struct WindowRef {
        Window* ptr;
        Window* get() const { return ptr; }
        Window* operator->() const { return ptr; }
        bool operator!=(std::nullptr_t) const { return ptr != nullptr; }
        bool operator==(const WindowRef& other) const { return ptr == other.ptr; }
    } mConsumer{&window};
    void close(int fd) { closedDuplicate = fd; }
    bool cancelOldBuffer(const std::vector<size_t>&, ANativeWindowBuffer*, int) {
        assert(false);
        return false;
    }
    bool shouldLogError(android::status_t status, int) { return status != OK; }
    void notifyBufferReleased(ANativeWindowBuffer*) { ++released; }
    int complete(ANativeWindowBuffer* anwBuffer, android::sp<android::Fence>& releaseFence,
                 int anwReleaseFence) {
        using android::Fence;
        using android::sp;
        using android::status_t;
        int bufferStatus = CAMERA_BUFFER_STATUS_OK;
        const bool wrongSurfaceId = false;
        const int64_t timestamp = 1;
        android::status_t res = OK;
        const std::vector<size_t> surface_ids;
        const WindowRef currentConsumer = mConsumer;
        const int state = mState;
        auto* releaseFenceOut = &trackedFence;
#include "TakuReturnBuffer.inc"
        return res;
    }
};

static std::string statusJson() {
    FILE* output = tmpfile(); assert(output);
    android::taku_pixel::writeStatus(fileno(output));
    rewind(output);
    std::string value; char chunk[512];
    while (const size_t count = fread(chunk, 1, sizeof(chunk), output)) value.append(chunk, count);
    fclose(output);
    return value;
}
static uint64_t counter(const std::string& json, android::taku_pixel::FrameGate gate) {
    const std::string key = std::string("\"") +
            android::taku_pixel::kFrameGateNames[static_cast<size_t>(gate)] + "\":";
    const auto position = json.find(key); assert(position != std::string::npos);
    return std::stoull(json.substr(position + key.size()));
}

namespace taku::camera::ai {
static int frames;
static std::vector<std::pair<int, int>> retired;
static std::vector<std::pair<int, int>> identities;
AIBinder* createBridgeBinder() { static AIBinder binder; return &binder; }
bool requested() { return android::base::on; }
void invalidateCloudStream(int32_t camera, int32_t stream) { retired.emplace_back(camera, stream); }
bool processYuv(const android_ycbcr& planes, uint32_t, uint32_t,
        int32_t camera, int32_t sequence, int32_t stream, bool) {
    ++frames; identities.emplace_back(camera, stream);
    assert(sequence > 0);
    *static_cast<uint8_t*>(planes.y) = 77;
    return true;
}
}

int main() {
    using namespace android;
    using namespace android::taku_pixel;
    using namespace taku::camera::ai;
    sp<IBinder> cpp = new BBinder;
    AIBinder* converted = AIBinder_fromPlatformBinder(cpp);
    assert(AIBinder_setExtension(converted, createBridgeBinder()) == -38);
    const int previousNdkAttempts = gNdkExtensionAttempts;
    attachBridge(cpp);
    assert(cpp->localBinder()->sets == 1 && cpp->localBinder()->getExtension());
    assert(gNdkExtensionAttempts == previousNdkAttempts);
    // Existing extensions and already-published service binders are preserved.
    sp<IBinder> existing = cpp->localBinder()->getExtension();
    attachBridge(cpp);
    assert(cpp->localBinder()->sets == 1 && cpp->localBinder()->getExtension().get() == existing.get());
    sp<IBinder> published = new BBinder;
    published->localBinder()->parceled = true;
    attachBridge(published);
    assert(published->localBinder()->sets == 0);
    sp<IBinder> remote = new IBinder;
    attachBridge(remote);
    assert(!remote->localBinder());
    auto session = std::make_shared<Session>();
    taku::camera::pixel::StreamPolicy policy{640, 480, 35, 0, true, false, true, true};
    Stream first("org.taku.tryon", "1", 0, policy, session);
    assert(first.consumerUsage(0) == 0);
    session->configure(true);
    assert(first.consumerUsage(0) == 0x33);
    first.resume(); // actual framework queue configuration has succeeded
    session->complete(); // all HAL and output stream configurations succeeded
    ANativeWindowBuffer buffer{new GraphicBuffer};
    sp<Fence> hal = new Fence(11, true), result = hal;
    assert(first.process(&buffer, hal, &result, true));
    assert(frames == 1 && buffer.graphic->y[0] == 77);
    assert(buffer.graphic->receivedFence == -1); // original HAL FD is never passed/consumed
    assert(buffer.graphic->unlocks == 1 && result->get() != hal->get());
    const auto originalProducer = identities.back();
    assert(originalProducer.first == 1 && originalProducer.second > 0);
    // Pending HAL fence skips all CPU mapping and retains the original result fence.
    sp<Fence> pending = new Fence(12, false); result = pending;
    assert(first.process(&buffer, pending, &result, true));
    assert(frames == 1 && buffer.graphic->locks == 1 && result->get() == 12);
    // Failed merge must forward the CPU completion fence, never the already-ready HAL fence.
    Fence::mergeFails = true; result = hal;
    assert(first.process(&buffer, hal, &result, true));
    assert(result->get() == buffer.graphic->unlockFd && frames == 2);
    Fence::mergeFails = false;
    // A mapper error after lock still publishes the CPU fence on the ERROR path.
    buffer.graphic->unlockStatus = -1; result = hal;
    assert(!first.process(&buffer, hal, &result, true));
    assert(result->get() != hal->get() && buffer.graphic->unlocks == 3);
    buffer.graphic->unlockStatus = 0;
    buffer.graphic->badLayout = true; result = hal;
    assert(first.process(&buffer, hal, &result, true));
    assert(frames == 3 && buffer.graphic->unlocks == 4);
    buffer.graphic->badLayout = false;
    // OFF and incompatible/private/protected paths never map.
    const int previousLocks = buffer.graphic->locks;
    base::on = false; assert(first.process(&buffer, hal, &result, true));
    base::on = true; assert(first.process(&buffer, hal, &result, false));
    buffer.graphic->usage |= GRALLOC_USAGE_PROTECTED;
    assert(first.process(&buffer, hal, &result, true));
    assert(buffer.graphic->locks == previousLocks);
    buffer.graphic->usage = 0x33;
    // Two streams have independent identities; retiring one never invalidates its sibling.
    Stream second("us.zoom.videomeetings", "1", 0, policy, session);
    second.resume();
    assert(second.process(&buffer, hal, &result, true));
    const auto sibling = identities.back(); assert(sibling != originalProducer);
    first.close(); assert(retired.back() == originalProducer && retired.back() != sibling);
    const int framesAtClose = frames;
    assert(first.process(&buffer, hal, &result, true));
    assert(frames == framesAtClose); // same-session late callback cannot restart a closed queue
    first.resume();
    assert(first.process(&buffer, hal, &result, true));
    assert(identities.back() != originalProducer && identities.back() != sibling);
    // Real reconfigure and stop rotate/revoke producer state without changing sensor metadata.
    const auto beforeConfig = identities.back();
    session->configure(true);
    const int beforeIncompleteConfig = frames;
    assert(first.process(&buffer, hal, &result, true));
    assert(frames == beforeIncompleteConfig); // no source from an incomplete reconfiguration
    session->complete(); assert(first.process(&buffer, hal, &result, true));
    assert(identities.back() != beforeConfig && retired.back() == beforeConfig);
    const int beforeStop = frames;
    session->configure(false); assert(first.process(&buffer, hal, &result, true));
    assert(frames == beforeStop);
    // Unknown packages/IDs and RGBA never change usage or enter this YCbCr adapter.
    session->configure(true);
    session->complete();
    Stream outsider("com.example.app", "1", 0, policy, session);
    Stream invalidId("us.zoom.videomeetings", "fake", 0, policy, session);
    policy.format = 1;
    Stream rgba("org.taku.tryon", "1", 0, policy, session);
    assert(outsider.consumerUsage(0) == 0 && invalidId.consumerUsage(0) == 0 && rgba.consumerUsage(0) == 0);
    outsider.resume(); invalidId.resume(); rgba.resume();
    assert(outsider.process(&buffer, hal, &result, true));
    assert(invalidId.process(&buffer, hal, &result, true));
    assert(rgba.process(&buffer, hal, &result, true));
    assert(frames == beforeStop);

    // Reproduce the actual defect: HAL sees the advertised CPU bits, but the
    // old native_window_set_usage call still allocates a read-only CPU buffer.
    auto allocationSession = std::make_shared<Session>();
    taku::camera::pixel::StreamPolicy zoomPolicy{640, 480, 35, 3, true, false, true, true};
    Stream allocationStream("us.zoom.videomeetings", "1", 0, zoomPolicy, allocationSession);
    allocationSession->configure(true);
    assert(allocationStream.consumerUsage(3) == 0x33);
    QueueAllocationProbe queue; queue.mTakuPixelStream = &allocationStream;
    assert(queue.before() == OK && queue.window.usage == 0x20003);
    allocationStream.resume(); allocationSession->complete();
    ANativeWindowBuffer allocated{new GraphicBuffer}; allocated.graphic->usage = queue.window.usage;
    int allocationFrames = frames;
    assert(allocationStream.process(&allocated, hal, &result, true));
    assert(frames == allocationFrames && allocated.graphic->locks == 0);
    // Apply the real queue callsite. The original HAL usage value is retained.
    assert(queue.configure() == OK && queue.window.usage == 0x20033 && queue.mUsage == 0x20003);
    allocated.graphic->usage = queue.window.usage;
    assert(allocationStream.process(&allocated, hal, &result, true));
    assert(frames == allocationFrames + 1);
    const auto allocatedProducer = identities.back();
    // Seamless queue reconnect: same Session revision, close revoked producer.
    // Existing consumerUsage semantics stay unchanged, while actual allocation
    // can establish a new producer WITHOUT making late frames queue-ready.
    allocationStream.close();
    assert(allocationStream.consumerUsage(0x20003) == 0x20003);
    assert(queue.configure() == OK && queue.window.usage == 0x20033);
    allocationFrames = frames;
    const int oldLocks = allocated.graphic->locks;
    assert(allocationStream.process(&allocated, hal, &result, true));
    assert(frames == allocationFrames && allocated.graphic->locks == oldLocks);
    allocationStream.resume();
    assert(allocationStream.process(&allocated, hal, &result, true));
    assert(frames == allocationFrames + 1 && identities.back() != allocatedProducer);
    // First configuration also succeeds before complete/resume and without any
    // preceding consumerUsage query. Allocation itself cannot admit a frame.
    auto initialSession = std::make_shared<Session>();
    Stream initial("us.zoom.videomeetings", "1", 0, zoomPolicy, initialSession);
    initialSession->configure(true);
    QueueAllocationProbe initialQueue; initialQueue.mTakuPixelStream = &initial;
    assert(initialQueue.configure() == OK && initialQueue.window.usage == 0x20033);
    initialSession->complete(); allocationFrames = frames;
    assert(initial.process(&allocated, hal, &result, true) && frames == allocationFrames);
    initial.resume(); assert(initial.process(&allocated, hal, &result, true));
    assert(frames == allocationFrames + 1);
    // Every noncandidate preserves its exact producer flags at the actual API.
    const auto unchangedUsage = [&](const char* package, const char* camera,
            taku::camera::pixel::StreamPolicy candidate, uint64_t producer, bool normal = true) {
        auto candidateSession = std::make_shared<Session>(); candidateSession->configure(normal);
        Stream candidateStream(package, camera, 0, candidate, candidateSession);
        QueueAllocationProbe candidateQueue; candidateQueue.mTakuPixelStream = &candidateStream;
        candidateQueue.mUsage = producer;
        assert(candidateQueue.configure() == OK && candidateQueue.window.usage == producer &&
               candidateQueue.mUsage == producer);
    };
    unchangedUsage("com.example.app", "1", zoomPolicy, 0x20003);
    unchangedUsage("us.zoom.videomeetings", "fake", zoomPolicy, 0x20003);
    unchangedUsage("us.zoom.videomeetings", "1", zoomPolicy, 0x20003, false);
    auto denied = zoomPolicy; denied.format = 32;
    unchangedUsage("us.zoom.videomeetings", "1", denied, 0x20003); // RAW
    denied = zoomPolicy; denied.standardDynamicRange = false;
    unchangedUsage("us.zoom.videomeetings", "1", denied, 0x20003); // HDR
    denied = zoomPolicy; denied.usage |= GRALLOC_USAGE_PROTECTED;
    unchangedUsage("us.zoom.videomeetings", "1", denied, 0x20003); // protected consumer
    unchangedUsage("us.zoom.videomeetings", "1", zoomPolicy,
                   0x20003 | GRALLOC_USAGE_PROTECTED); // protected HAL producer
    denied = zoomPolicy; denied.internalCamera = false;
    unchangedUsage("us.zoom.videomeetings", "1", denied, 0x20003);
    denied = zoomPolicy; denied.width = 1290;
    unchangedUsage("us.zoom.videomeetings", "1", denied, 0x20003);
    QueueAllocationProbe noHook; // Includes shared/deferred streams: no Taku hook exists.
    assert(noHook.configure() == OK && noHook.window.usage == noHook.mUsage && noHook.window.queries == 0);
    queue.window.consumerUsage = GRALLOC_USAGE_PROTECTED;
    assert(queue.configure() == OK && queue.window.usage == queue.mUsage);
    auto unknownConsumerPolicy = zoomPolicy; unknownConsumerPolicy.usage = 0;
    Stream realProtected("us.zoom.videomeetings", "1", 0, unknownConsumerPolicy, allocationSession);
    QueueAllocationProbe protectedQueue; protectedQueue.mTakuPixelStream = &realProtected;
    protectedQueue.window.consumerUsage = GRALLOC_USAGE_PROTECTED;
    assert(protectedQueue.configure() == OK && protectedQueue.window.usage == protectedQueue.mUsage);
    queue.window.consumerUsage = 3; queue.window.queryResult = -19;
    assert(queue.configure() == OK && queue.window.usage == queue.mUsage);
    queue.window.result = -22;
    assert(queue.configure() == -22); // Query failure still retains the old set_usage error.
    queue.window.result = 0; queue.window.queryResult = 0;
    base::on = false;
    assert(queue.configure() == OK && queue.window.usage == 0x20033); // prepare for a later ON
    base::on = true; base::selected = false;
    assert(queue.configure() == OK && queue.window.usage == queue.mUsage);
    base::selected = true;

    // Assert the actual production gate classifies only its first rejection.
    // Every rejected frame also records processEntered; buffer eligibility
    // failures additionally record the generic bufferRejected gate.
    const auto rejected = [&](FrameGate gate, bool bufferRejection, const std::function<void()>& call) {
        const auto before = statusJson();
        call();
        const auto after = statusJson();
        for (size_t index = 0; index < static_cast<size_t>(FrameGate::Count); ++index) {
            const auto actual = static_cast<FrameGate>(index);
            const uint64_t delta = actual == FrameGate::ProcessEntered || actual == gate ||
                    (bufferRejection && actual == FrameGate::BufferRejected) ? 1 : 0;
            assert(counter(after, actual) == counter(before, actual) + delta);
        }
    };
    auto configured = std::make_shared<Session>();
    Stream checked("us.zoom.videomeetings", "1", 0,
            {640, 480, 35, 0, true, false, true, true}, configured);
    ANativeWindowBuffer valid{new GraphicBuffer};
    const auto process = [&] { assert(checked.process(&valid, hal, &result, true)); };
    rejected(FrameGate::SessionNotReady, false, process);
    configured->configure(true); configured->complete();
    rejected(FrameGate::QueueNotReady, false, process);
    checked.resume();
    rejected(FrameGate::MissingNativeBuffer, false,
            [&] { assert(checked.process(nullptr, hal, &result, true)); });
    rejected(FrameGate::IncompatibleStream, false,
            [&] { assert(checked.process(&valid, hal, &result, false)); });
    rejected(FrameGate::MissingResultFence, true,
            [&] { assert(checked.process(&valid, hal, nullptr, true)); });
    rejected(FrameGate::MissingHalFence, true,
            [&] { assert(checked.process(&valid, {}, &result, true)); });
    ANativeWindowBuffer absent;
    rejected(FrameGate::MissingGraphicBuffer, true,
            [&] { assert(checked.process(&absent, hal, &result, true)); });
    auto handle = valid.graphic->handle; valid.graphic->handle = nullptr;
    rejected(FrameGate::MissingBufferHandle, true, process); valid.graphic->handle = handle;
    // Setting more than one invalid shape proves later gates do not run.
    valid.graphic->width = 641; valid.graphic->height = 481;
    rejected(FrameGate::WidthMismatch, true, process); valid.graphic->width = 640;
    rejected(FrameGate::HeightMismatch, true, process); valid.graphic->height = 480;
    valid.graphic->layers = 2;
    rejected(FrameGate::LayerCountMismatch, true, process); valid.graphic->layers = 1;
    valid.graphic->format = 1;
    rejected(FrameGate::UnsupportedFormat, true, process); valid.graphic->format = 35;
    valid.graphic->usage = GRALLOC_USAGE_PROTECTED;
    rejected(FrameGate::ProtectedUsage, true, process);
    valid.graphic->usage = GRALLOC_USAGE_SW_WRITE_OFTEN;
    rejected(FrameGate::CpuReadMissing, true, process);
    valid.graphic->usage = GRALLOC_USAGE_SW_READ_OFTEN;
    rejected(FrameGate::CpuWriteMissing, true, process); valid.graphic->usage = 0x33;
    base::selected = false;
    rejected(FrameGate::PolicyIneligible, true, process); base::selected = true;
    base::on = false;
    rejected(FrameGate::EffectsDisabled, false, process); base::on = true;
    rejected(FrameGate::FenceNotReady, false,
            [&] { assert(checked.process(&valid, pending, &result, true)); });
    valid.graphic->lockStatus = -1;
    rejected(FrameGate::MapperFailure, false, process); valid.graphic->lockStatus = 0;
    valid.graphic->badLayout = true;
    rejected(FrameGate::LayoutInvalid, false, process); valid.graphic->badLayout = false;
    configured->configure(true); base::selected = false; configured->complete();
    rejected(FrameGate::ProducerUnavailable, false, process); base::selected = true;
    Stream noSession("us.zoom.videomeetings", "1", 0,
            {640, 480, 35, 0, true, false, true, true}, {});
    rejected(FrameGate::SessionMissing, false,
            [&] { assert(noSession.process(&valid, hal, &result, true)); });

    // Failing to copy a valid CPU fence returns the slot after waiting. An unlock
    // that returns no fence leaves the normal queue path alone.
    checked.resume();
    ReturnBufferProbe fallback{&checked};
    Fence::dupFails = true;
    result = hal;
    assert(fallback.complete(&valid, result, 81) == OK);
    assert(result->get() != hal->get() && result->signalled);
    assert(fallback.window.cancels == 1 && fallback.released == 1);
    assert(fallback.window.cancelFence == -1 && fallback.window.waitedFdAtCancel == result->get());
    assert(Fence::waitedTimeoutMs == 3000);
    assert(fallback.closedDuplicate == 81);
    Fence::waitedFd = -1;
    valid.graphic->unlockFd = -1;
    result = hal;
    assert(fallback.complete(&valid, result, 82) == OK);
    assert(fallback.window.cancels == 1 && fallback.released == 1 && Fence::waitedFd == -1);
    assert(result.get() == hal.get());
    // A wait error or timeout abandons the stream without handing an
    // unconfirmed buffer back to the window. Framework accounting keeps its fence.
    for (int waitError : {-EINVAL, -ETIME}) {
        ReturnBufferProbe abandoned{&checked};
        Fence::waitError = waitError;
        valid.graphic->unlockFd = 23;
        result = hal;
        assert(abandoned.complete(&valid, result, 83) == ReturnBufferProbe::NO_INIT);
        assert(abandoned.mLock.locked && abandoned.mState == ReturnBufferProbe::STATE_ABANDONED);
        assert(abandoned.window.cancels == 0 && abandoned.released == 0);
        assert(Fence::waitedTimeoutMs == 3000 && Fence::waitedFd == result->get());
        assert(abandoned.trackedFence.get() == result.get());
    }
    Fence::waitError = 0;
    Fence::dupFails = false;

    assert(statusJson() == statusJson()); // Reading does not mutate counters/configuration.
    const auto json = statusJson();
    assert(json.find("us.zoom") == std::string::npos && json.find("org.taku") == std::string::npos);
    assert(json.find("\"processYuvReached\":") != std::string::npos);
    std::cout << "STATUS_JSON=" << json;
    std::cout << "Pixel platform adapter: production BBinder/transaction/lifecycle checks passed; Android APIs are test doubles\n";
}
