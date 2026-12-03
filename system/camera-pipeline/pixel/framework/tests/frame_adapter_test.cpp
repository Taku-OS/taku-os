// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
#include "TakuPixelFrameAdapter.h"
#include <atomic>
#include <cassert>
#include <chrono>
#include <future>
#include <iostream>
#include <string>
#include <thread>

using namespace android::taku_pixel;
struct Fake {
    bool allow = true, on = true, ready = true, mapped = true, layout = true;
    bool unmap = true, fence = true;
    int locks = 0, unlocks = 0, fences = 0;
    std::string calls;
    bool eligible() { calls += 'E'; return allow; }
    bool enabled() { calls += 'O'; return on; }
    bool fenceReady() { calls += 'F'; return ready; }
    bool lock() { calls += 'L'; ++locks; return mapped; }
    bool layoutValid() { calls += 'V'; return layout; }
    bool unlock() { calls += 'U'; ++unlocks; return unmap; }
    bool publishFence() { calls += 'P'; ++fences; return fence; }
};

int main() {
    int checks = 0;
    for (int bit = 0; bit < 256; ++bit) {
        Fake value;
        value.allow = bit & 1; value.on = bit & 2; value.ready = bit & 4;
        value.mapped = bit & 8; value.layout = bit & 16;
        value.unmap = bit & 32; value.fence = bit & 64;
        Fake plain = value;
        FrameDiagnostics diagnostics;
        int processed = 0;
        bool result = processMappedFrame(value, [&] { ++processed; value.calls += 'X'; }, &diagnostics);
        int plainProcessed = 0;
        const bool plainResult = processMappedFrame(plain, [&] { ++plainProcessed; plain.calls += 'X'; });
        const bool locks = value.allow && value.on && value.ready;
        const bool succeeds = locks && value.mapped;
        assert(value.locks == (locks ? 1 : 0)); ++checks;
        assert(value.unlocks == (succeeds ? 1 : 0)); ++checks;
        assert(value.fences == (succeeds ? 1 : 0)); ++checks;
        assert(processed == (succeeds && value.layout ? 1 : 0)); ++checks;
        assert(result == (!succeeds || value.unmap && value.fence)); ++checks;
        if (succeeds) { assert(value.calls.find("UP") != std::string::npos); ++checks; }
        // Diagnostics preserve exactly the existing short-circuit/API-call order,
        // including publication after an unlock error and the no-diagnostics API.
        assert(result == plainResult && processed == plainProcessed && value.calls == plain.calls); ++checks;
        for (size_t index = 0; index < static_cast<size_t>(FrameGate::Count); ++index) {
            const auto gate = static_cast<FrameGate>(index);
            bool expected = false;
            switch (gate) {
                case FrameGate::BufferRejected: expected = !value.allow; break;
                case FrameGate::EffectsDisabled: expected = value.allow && !value.on; break;
                case FrameGate::FenceNotReady: expected = value.allow && value.on && !value.ready; break;
                case FrameGate::MapperFailure: expected = locks && !value.mapped; break;
                case FrameGate::LayoutInvalid: expected = succeeds && !value.layout; break;
                case FrameGate::ProcessYuvReached: expected = succeeds && value.layout; break;
                case FrameGate::UnlockFailure: expected = succeeds && !value.unmap; break;
                case FrameGate::PublishFenceFailure: expected = succeeds && !value.fence; break;
                default: break;
            }
            assert(diagnostics.count(gate) == (expected ? 1 : 0)); ++checks;
        }
    }
    // A rejected-buffer sample is either absent/busy or one coherent tuple,
    // even while multiple camera threads increment counters and replace it.
    FrameDiagnostics concurrent;
    assert(concurrent.rejectedBuffer().available && !concurrent.rejectedBuffer().observed); ++checks;
    std::atomic<int> writersDone{0};
    const auto writerTask = [&] {
        for (uint32_t index = 1; index <= 10000; ++index) {
            concurrent.note(FrameGate::WidthMismatch);
            concurrent.rejectBuffer(index, index + 1, 1, 35,
                    (uint64_t(index) << 32) | uint64_t(index + 1));
        }
        writersDone.fetch_add(1, std::memory_order_release);
    };
    std::thread one(writerTask), two(writerTask);
    while (writersDone.load(std::memory_order_acquire) != 2) {
        const auto sample = concurrent.rejectedBuffer();
        if (sample.available && sample.observed) {
            assert(sample.height == sample.width + 1 && sample.layers == 1 && sample.format == 35);
            assert(sample.usage == ((uint64_t(sample.width) << 32) | sample.height));
        }
    }
    one.join(); two.join();
    assert(concurrent.count(FrameGate::WidthMismatch) == 20000); ++checks;
    const auto last = concurrent.rejectedBuffer();
    assert(last.available && last.observed && last.height == last.width + 1); ++checks;
    Session session;
    {
        auto view = session.read(); assert(view.lock.owns_lock() && !view.normal && view.revision == 0); ++checks;
    }
    session.configure(true);
    { auto incomplete = session.read(); assert(incomplete.normal && !incomplete.ready); ++checks; }
    session.complete();
    auto first = session.read(); assert(first.normal && first.ready && first.revision == 1); ++checks;
    std::promise<void> configured;
    auto finished = configured.get_future();
    std::thread writer([&] { session.configure(false); configured.set_value(); });
    // A frame lease prevents a configuration change from publishing in its middle.
    assert(finished.wait_for(std::chrono::milliseconds(20)) == std::future_status::timeout); ++checks;
    first.lock.unlock();
    assert(finished.wait_for(std::chrono::seconds(2)) == std::future_status::ready); ++checks;
    writer.join();
    auto stopped = session.read(); assert(!stopped.normal && stopped.revision == 2); ++checks;
    stopped.lock.unlock();
    session.configure(true);
    auto restarted = session.read(); assert(restarted.normal && restarted.revision == 3); ++checks;
    std::cout << "Pixel frame adapter: " << checks << " checks passed; no Android camera/model/device\n";
}
