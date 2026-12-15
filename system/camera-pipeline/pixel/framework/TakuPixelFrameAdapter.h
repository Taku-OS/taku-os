// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
#pragma once
#include <array>
#include <atomic>
#include <cstddef>
#include <cstdint>
#include <climits>
#include <mutex>
#include <shared_mutex>
#include <utility>

namespace android::taku_pixel {

// Process-local, read-only diagnostics. Counters are independently sampled and
// cumulative since cameraserver start; they are not a per-frame transaction.
enum class FrameGate : size_t {
    ProcessEntered, SessionMissing, SessionBusy, SessionNotReady, StreamBusy,
    QueueNotReady, ProducerUnavailable, MissingNativeBuffer, IncompatibleStream,
    SequenceExhausted, BufferRejected, PolicyIneligible, MissingResultFence,
    MissingHalFence, MissingGraphicBuffer, MissingBufferHandle, WidthMismatch,
    HeightMismatch, LayerCountMismatch, UnsupportedFormat, ProtectedUsage,
    CpuReadMissing, CpuWriteMissing, EffectsDisabled, FenceNotReady, MapperFailure,
    LayoutInvalid, ProcessYuvReached, UnlockFailure, PublishFenceFailure,
    ResumeEntered, QueueResumed, Count
};
inline constexpr const char* kFrameGateNames[] = {
    "processEntered", "sessionMissing", "sessionBusy", "sessionNotReady", "streamBusy",
    "queueNotReady", "producerUnavailable", "missingNativeBuffer", "incompatibleStream",
    "sequenceExhausted", "bufferRejected", "policyIneligible", "missingResultFence",
    "missingHalFence", "missingGraphicBuffer", "missingBufferHandle", "widthMismatch",
    "heightMismatch", "layerCountMismatch", "unsupportedFormat", "protectedUsage",
    "cpuReadMissing", "cpuWriteMissing", "effectsDisabled", "fenceNotReady", "mapperFailure",
    "layoutInvalid", "processYuvReached", "unlockFailure", "publishFenceFailure",
    "resumeEntered", "queueResumed"
};
static_assert(sizeof(kFrameGateNames) / sizeof(kFrameGateNames[0]) ==
              static_cast<size_t>(FrameGate::Count));

class FrameDiagnostics {
public:
    struct RejectedBuffer {
        bool available = true, observed = false;
        uint32_t width = 0, height = 0, layers = 0;
        int32_t format = 0;
        uint64_t usage = 0;
    };
    FrameDiagnostics() {
        for (auto& counter : mCounts) counter.store(0, std::memory_order_relaxed);
    }
    void note(FrameGate gate) {
        mCounts[static_cast<size_t>(gate)].fetch_add(1, std::memory_order_relaxed);
    }
    uint64_t count(FrameGate gate) const {
        return mCounts[static_cast<size_t>(gate)].load(std::memory_order_relaxed);
    }
    void rejectBuffer(uint32_t width, uint32_t height, uint32_t layers,
                      int32_t format, uint64_t usage) {
        // Never wait for a diagnostic reader/writer on the camera path. A busy
        // sample is dropped; the independent rejection counter is still kept.
        if (mSampleLock.test_and_set(std::memory_order_acquire)) return;
        mRejectedBuffer = {true, true, width, height, layers, format, usage};
        mSampleLock.clear(std::memory_order_release);
    }
    RejectedBuffer rejectedBuffer() const {
        // Readers acquire the same flag: ordinary metadata fields never race.
        if (mSampleLock.test_and_set(std::memory_order_acquire)) {
            RejectedBuffer busy; busy.available = false; return busy;
        }
        const auto sample = mRejectedBuffer;
        mSampleLock.clear(std::memory_order_release);
        return sample;
    }
private:
    std::array<std::atomic<uint64_t>, static_cast<size_t>(FrameGate::Count)> mCounts;
    mutable std::atomic_flag mSampleLock = ATOMIC_FLAG_INIT;
    RejectedBuffer mRejectedBuffer;
};

// A configuration change is linearized after already admitted frame edits.
// Readers never wait behind configuration: a busy session passes raw frames.
class Session {
public:
    struct View {
        std::shared_lock<std::shared_mutex> lock;
        uint64_t revision;
        bool normal;
        bool ready;
    };
    void configure(bool normal) {
        std::unique_lock lock(mMutex);
        if (mRevision == UINT64_MAX) { mNormal = false; mReady = false; return; }
        ++mRevision; mNormal = normal; mReady = false;
    }
    void complete() {
        std::unique_lock lock(mMutex);
        mReady = mNormal;
    }
    View read() {
        std::shared_lock lock(mMutex, std::try_to_lock);
        if (!lock.owns_lock()) return {std::move(lock), 0, false, false};
        return {std::move(lock), mRevision, mNormal, mReady};
    }
private:
    std::shared_mutex mMutex;
    uint64_t mRevision = 0;
    bool mNormal = false;
    bool mReady = false;
};

// The same map/process/unmap/fence transaction is exercised by host tests.
// Ops owns no original HAL fence: it polls it and only duplicates/merges fences.
template <class Ops, class Process>
bool processMappedFrame(Ops& ops, Process process, FrameDiagnostics* diagnostics = nullptr) {
    const auto note = [diagnostics](FrameGate gate) { if (diagnostics) diagnostics->note(gate); };
    if (!ops.eligible()) { note(FrameGate::BufferRejected); return true; }
    if (!ops.enabled()) { note(FrameGate::EffectsDisabled); return true; }
    if (!ops.fenceReady()) { note(FrameGate::FenceNotReady); return true; }
    if (!ops.lock()) { note(FrameGate::MapperFailure); return true; }
    // A successful lock ALWAYS has one unlock, even for unsupported planes or
    // an unchanged frame. Unlock may itself produce an asynchronous cache fence.
    if (ops.layoutValid()) { note(FrameGate::ProcessYuvReached); process(); }
    else note(FrameGate::LayoutInvalid);
    const bool unlocked = ops.unlock();
    if (!unlocked) note(FrameGate::UnlockFailure);
    // Even an unlock error may return a fence. Retain/forward it on the ERROR
    // buffer path rather than closing an outstanding cache-maintenance fence.
    const bool published = ops.publishFence();
    if (!published) note(FrameGate::PublishFenceFailure);
    return unlocked && published;
}

}  // namespace android::taku_pixel
