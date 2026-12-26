// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
// Bounded CPU-copy bridge for the explicitly selected ranchu development image.
#include "TakuAiBridge.h"
#include "TakuYuvLayout.h"

#include <android/binder_auto_utils.h>
#include <android/binder_parcel.h>
#include <android/binder_ibinder_platform.h>
#include <android/binder_stability.h>
#include <android/log.h>
#include <cutils/ashmem.h>
#include <libyuv/convert.h>
#include <libyuv/convert_argb.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/system_properties.h>
#include <unistd.h>

#include <array>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cerrno>
#include <cstring>
#include <deque>
#include <memory>
#include <mutex>
#include <new>
#include <thread>
#include <vector>

namespace taku::camera::ai {
namespace {
using Clock = std::chrono::steady_clock;
int64_t nowNs() {
    return std::chrono::duration_cast<std::chrono::nanoseconds>(Clock::now().time_since_epoch()).count();
}
void logJpegResult(uint32_t width, uint32_t height, int32_t camera, int32_t frame,
                   int32_t stream, int64_t sequence, int64_t copied, int64_t deadline, bool applied,
                   int64_t finished = 0) {
    __android_log_print(ANDROID_LOG_INFO, "TakuAiJpeg",
        "{\"event\":\"jpeg_result\",\"camera_id\":%d,\"frame_number\":%d,\"stream_id\":%d,"
        "\"width\":%u,\"height\":%u,\"frame_id\":%lld,\"timestamp_ns\":%lld,"
        "\"deadline_ns\":%lld,\"finished_ns\":%lld,\"status\":\"%s\",\"applied\":%s}",
        camera, frame, stream, width, height, static_cast<long long>(sequence),
        static_cast<long long>(copied), static_cast<long long>(deadline),
        static_cast<long long>(finished ? finished : nowNs()), applied ? "applied" : "fallback", applied ? "true" : "false");
}
struct Config { bool enabled = false; int64_t generation = 0; };
Config config() {
    Config value;
    if (const prop_info* p = __system_property_find(kAiPropertyName)) {
        __system_property_read_callback(p, [](void* cookie, const char*, const char* text, uint32_t serial) {
            auto& value = *static_cast<Config*>(cookie);
            value.enabled = std::strcmp(text, "1") == 0;
            value.generation = serial;
        }, &value);
    }
    return value;
}
// Optional metadata-only final HAL decisions. The standard tag gate defaults to
// INFO, so DEBUG tracing is off unless explicitly enabled by the diagnostic run.
// State and format are fixed-size; no camera pixels, strings or containers are allocated.
struct FrameTrace {
    const bool enabled = __android_log_is_loggable(ANDROID_LOG_DEBUG, "TakuAiFrame", ANDROID_LOG_INFO);
    uint32_t width, height;
    int32_t camera, frame, stream;
    bool jpeg, applied = false, countedRequest = false;
    int32_t serviceStatus = -1;
    const char* outcome = "unclassified";
    int64_t sequence = 0, generation = 0, epoch = 0, copied = 0, deadline = 0, finished = 0;
    int64_t copyIn = 0, wait = 0, roundTrip = 0, copyOut = 0, gateWait = 0;
    FrameTrace(uint32_t w, uint32_t h, int32_t c, int32_t f, int32_t s, bool still)
        : width(w), height(h), camera(c), frame(f), stream(s), jpeg(still) {
        if (enabled) copied = nowNs();
    }
    bool decision(bool value, const char* reason, int64_t finishedNs = 0) {
        if (enabled) { applied = value; outcome = reason; finished = finishedNs ? finishedNs : nowNs(); }
        return value;
    }
    ~FrameTrace() {
        if (!enabled) return;
        __android_log_print(ANDROID_LOG_DEBUG, "TakuAiFrame",
            "{\"event\":\"frame_result\",\"camera_id\":%d,\"frame_number\":%d,\"stream_id\":%d,"
            "\"width\":%u,\"height\":%u,\"sequence\":%lld,\"generation\":%lld,\"epoch\":%lld,"
            "\"copied_ns\":%lld,\"deadline_ns\":%lld,\"finished_ns\":%lld,\"jpeg\":%s,"
            "\"applied\":%s,\"outcome\":\"%s\",\"counted_request\":%s,\"service_status\":%d,"
            "\"copy_in_ns\":%lld,\"wait_ns\":%lld,\"roundtrip_ns\":%lld,\"copy_out_ns\":%lld,\"gate_wait_ns\":%lld}",
            camera, frame, stream, width, height, static_cast<long long>(sequence),
            static_cast<long long>(generation), static_cast<long long>(epoch), static_cast<long long>(copied),
            static_cast<long long>(deadline), static_cast<long long>(finished ? finished : nowNs()), jpeg ? "true" : "false",
            applied ? "true" : "false", outcome, countedRequest ? "true" : "false", serviceStatus,
            static_cast<long long>(copyIn), static_cast<long long>(wait), static_cast<long long>(roundTrip),
            static_cast<long long>(copyOut), static_cast<long long>(gateWait));
    }
};
struct Histogram {
    // 250 us bins, final bin includes >127.75 ms. No frame/image data retained.
    std::array<std::atomic<uint64_t>, 512> bins{};
    void add(int64_t ns) { bins[std::min<int64_t>(511, std::max<int64_t>(0, ns / 250000))]++; }
    int64_t percentile(unsigned percent) const {
        uint64_t total = 0, seen = 0;
        for (const auto& v : bins) total += v.load();
        if (!total) return 0;
        const uint64_t target = (total * percent + 99) / 100;
        for (size_t i = 0; i < bins.size(); ++i) {
            seen += bins[i].load();
            if (seen >= target) return static_cast<int64_t>(i + 1) * 250;
        }
        return 128000;
    }
};
struct Metrics {
    std::atomic<uint64_t> submitted{}, applied{}, busy{}, timeout{}, rejected{}, failed{}, deaths{}, attached{};
    std::atomic<uint64_t> noService{}, requests{}, fallback{}, finished{}, stale{};
    std::atomic<uint64_t> cloudHeld{}, cloudExpired{};
    Histogram copyIn, dispatch, roundTrip, copyOut;
};
enum class State { Free, Writing, Pending, Done, Expired };
struct Slot {
    State state = State::Free;
    int64_t sequence = 0, generation = 0, copiedNs = 0, deadlineNs = 0;
    int64_t cloudSegment = 0, cloudValidUntilNs = 0;
    int32_t camera = -1, frame = -1, stream = -1, width = 0, height = 0, status = -1;
    int32_t cloudCacheIndex = -1;
    std::vector<uint8_t> i420;
};
struct CloudCache {
    std::vector<uint8_t> pixels;
    int32_t stream = -1, width = 0, height = 0;
    int64_t segment = 0, sequence = 0, validUntilNs = 0;
    uint64_t lastUse = 0;
};
struct Connection {
    ndk::SpAIBinder processor;
    void* mapping = MAP_FAILED;
    int32_t protocolVersion = kProtocolVersion;
    int32_t poolBytes = kPoolBytes, frameBytes = kFrameBytes, maxHeight = kMaxHeight;
    int64_t epoch = 0;
    std::atomic<bool> alive{true};
    std::mutex mutex;
    std::condition_variable completed;
    std::condition_variable* gateChanged = nullptr;
    std::array<Slot, kSlots> slots;
    // Fixed native-owned storage, never retained camera mapper pointers. Two
    // streams (typically preview and encoder) cannot invalidate one another.
    // Storage is preallocated at attach and never resized in the frame path.
    std::array<CloudCache, kCloudCacheSlots> cloudCaches;
    int32_t cloudCamera = -1;
    int64_t cloudGeneration = -1, nextCloudSegment = 0;
    uint64_t cloudUse = 0;
    void clearCloudEntry(CloudCache& cache) {
        cache.validUntilNs = 0;
        cache.sequence = 0;
        cache.segment = ++nextCloudSegment;
    }
    void clearCloud() {
        for (auto& cache : cloudCaches) {
            clearCloudEntry(cache);
            cache.stream = -1; cache.width = 0; cache.height = 0; cache.lastUse = 0;
        }
        cloudCamera = -1; cloudGeneration = -1;
    }
    void observeCloudContext(int32_t camera, int64_t generation) {
        if (cloudCamera == camera && cloudGeneration == generation) return;
        clearCloud();
        cloudCamera = camera; cloudGeneration = generation;
    }
    int selectCloudStream(int32_t stream, int32_t width, int32_t height) {
        int index = -1;
        for (int i = 0; i < kCloudCacheSlots; ++i) {
            if (cloudCaches[i].stream == stream) { index = i; break; }
        }
        if (index < 0) {
            // Empty slots precede deterministic least-recently-used eviction.
            for (int i = 0; i < kCloudCacheSlots; ++i) {
                if (cloudCaches[i].stream < 0) { index = i; break; }
                if (index < 0 || cloudCaches[i].lastUse < cloudCaches[index].lastUse) index = i;
            }
        }
        auto& cache = cloudCaches[index];
        if (cache.stream != stream || cache.width != width || cache.height != height) {
            clearCloudEntry(cache);
            cache.stream = stream; cache.width = width; cache.height = height;
        }
        cache.lastUse = ++cloudUse;
        return index;
    }
    AIBinder_DeathRecipient* deathRecipient = nullptr;
    void* deathCookie = nullptr;
    ~Connection() {
        if (deathCookie) AIBinder_unlinkToDeath(processor.get(), deathRecipient, deathCookie);
        if (mapping != MAP_FAILED) munmap(mapping, poolBytes);
    }
    uint8_t* input(int slot) { return static_cast<uint8_t*>(mapping) + size_t(slot) * 2 * frameBytes; }
    uint8_t* output(int slot) { return input(slot) + frameBytes; }
    void disconnect() {
        {
            std::lock_guard lock(mutex);
            alive = false;
            clearCloud();
        }
        completed.notify_all();
        if (gateChanged) gateChanged->notify_all();
    }
};
struct DeathCookie { std::weak_ptr<Connection> connection; Metrics* metrics; };
void onDeath(void* cookie) {
    auto* death = static_cast<DeathCookie*>(cookie);
    if (auto c = death->connection.lock()) { c->disconnect(); death->metrics->deaths++; }
}
void onUnlinked(void* cookie) { delete static_cast<DeathCookie*>(cookie); }
void* create(void* value);
void destroy(void*);
binder_status_t unusedTransaction(AIBinder*, transaction_code_t, const AParcel*, AParcel*) {
    return STATUS_UNKNOWN_TRANSACTION;
}

// Private root-controller lease. No property writer or image payload is exposed.
constexpr int32_t kGateVersion = 1;
constexpr int64_t kMaxGateLeaseNs = 250000000;
constexpr const char* kGateControllerSid = "u:r:su:s0";
constexpr const char* kPixelBrokerSid = "u:r:taku_broker:s0";
struct GateRequest {
    int32_t version = 0, op = -1, expectedEnabled = -1, target = -1;
    ndk::SpAIBinder owner;
    int64_t id = 0, epoch = 0, serial = 0, duration = 0;
    std::array<int64_t, 4> digest{};
};
struct GateLease {
    ndk::SpAIBinder owner;
    std::shared_ptr<Connection> connection;
    int64_t id = 0, epoch = 0, serial = 0, deadline = 0;
    int32_t expectedEnabled = 0, target = 0, pid = 0;
    std::array<int64_t, 4> digest{};
    bool ready = false;
    std::atomic<bool> ownerDead{false};
    AIBinder_DeathRecipient* recipient = nullptr;
    void* cookie = nullptr;
    ~GateLease() { if (cookie) AIBinder_unlinkToDeath(owner.get(), recipient, cookie); }
};
struct GateDeathCookie { std::weak_ptr<GateLease> lease; std::condition_variable* changed; };
void onGateDeath(void* value) {
    auto* cookie = static_cast<GateDeathCookie*>(value);
    if (auto lease = cookie->lease.lock()) lease->ownerDead = true;
    cookie->changed->notify_all();
}
void onGateUnlinked(void* value) { delete static_cast<GateDeathCookie*>(value); }
class Bridge;
std::atomic<Bridge*> existingBridge{nullptr};
class Bridge {
public:
    Bridge() {
        deathRecipient = AIBinder_DeathRecipient_new(onDeath);
        AIBinder_DeathRecipient_setOnUnlinked(deathRecipient, onUnlinked);
        gateDeathRecipient = AIBinder_DeathRecipient_new(onGateDeath);
        AIBinder_DeathRecipient_setOnUnlinked(gateDeathRecipient, onGateUnlinked);
        processorClass = AIBinder_Class_define(kProcessorDescriptor, create, destroy, unusedTransaction);
        std::thread([this] { worker(); }).detach();
    }
    Metrics metrics;
    AIBinder_DeathRecipient* deathRecipient;
    AIBinder_Class* processorClass;
    std::mutex mutex;
    std::condition_variable work;
    std::shared_ptr<Connection> active;
    std::deque<std::pair<std::shared_ptr<Connection>, int>> queue;
    std::atomic<int64_t> sequence{0};
    AIBinder_DeathRecipient* gateDeathRecipient;
    std::condition_variable gateChanged;
    std::shared_ptr<GateLease> gate;
    // requested() reads only this hint: it must never hide waiting before the
    // real process arrival clock. All authoritative decisions hold mutex.
    std::atomic<bool> gateActive{false};
    std::atomic<bool> cloudInvalidationPending{false};
    int64_t nextGateId = 0;
    uint32_t activeCalls = 0;
    void releaseGateLocked() {
        gate.reset(); gateActive.store(false, std::memory_order_release);
        gateChanged.notify_all();
    }
    void expireGateLocked() {
        if (gate && (gate->ownerDead || nowNs() >= gate->deadline ||
            !gate->connection->alive || active != gate->connection)) releaseGateLocked();
    }
    bool drainedLocked(const std::shared_ptr<Connection>& c) {
        if (activeCalls) return false;
        std::lock_guard lock(c->mutex); // Sole lock order: Bridge -> Connection.
        for (const auto& slot : c->slots) if (slot.state != State::Free) return false;
        return true;
    }
    struct ActiveCall {
        Bridge* bridge = nullptr;
        ~ActiveCall() {
            if (!bridge) return;
            std::lock_guard lock(bridge->mutex);
            --bridge->activeCalls; bridge->gateChanged.notify_all();
        }
    };
    // Only reached through transact's UID/PID/SID checks. No shell or callback
    // executes while holding a native lock. The authorized writer lives in its JVM.
    binder_status_t controlGate(const AParcel* in, AParcel* out) {
        GateRequest r;
        if (AParcel_readInt32(in, &r.version) || AParcel_readInt32(in, &r.op) ||
            AParcel_readStrongBinder(in, r.owner.getR()) || AParcel_readInt64(in, &r.id) ||
            AParcel_readInt64(in, &r.epoch) || AParcel_readInt64(in, &r.serial) ||
            AParcel_readInt32(in, &r.expectedEnabled) || AParcel_readInt32(in, &r.target) ||
            AParcel_readInt64(in, &r.duration)) return STATUS_BAD_VALUE;
        for (auto& word : r.digest) if (AParcel_readInt64(in, &word)) return STATUS_BAD_VALUE;
        if (AParcel_getDataPosition(in) != AParcel_getDataSize(in) || r.version != kGateVersion ||
            r.op < 0 || r.op > 3 || !r.owner.get() || !AIBinder_isRemote(r.owner.get())) return STATUS_BAD_VALUE;
        std::unique_lock lock(mutex);
        expireGateLocked();
        auto reply = [&](int32_t status, int64_t id = 0, int64_t deadline = 0) {
            const auto current = config();
            if (AParcel_writeInt32(out, status) || AParcel_writeInt32(out, kGateVersion) ||
                AParcel_writeInt64(out, id) || AParcel_writeInt64(out, active ? active->epoch : 0) ||
                AParcel_writeInt64(out, current.generation) || AParcel_writeInt32(out, current.enabled ? 1 : 0) ||
                AParcel_writeInt64(out, deadline)) return STATUS_BAD_VALUE;
            return STATUS_OK;
        };
        if (r.op == 0) {
            if (r.id || r.epoch || r.serial || r.duration || r.expectedEnabled || r.target ||
                r.digest != std::array<int64_t, 4>{}) return STATUS_BAD_VALUE;
            return reply(active && active->alive ? 0 : -4, 0, kMaxGateLeaseNs);
        }
        if ((r.expectedEnabled != 0 && r.expectedEnabled != 1) || (r.target != 0 && r.target != 1) ||
            r.epoch <= 0 || r.serial < 0 || r.duration <= 0 || r.duration > kMaxGateLeaseNs)
            return STATUS_BAD_VALUE;
        if (r.op == 1) {
            if (r.id) return STATUS_BAD_VALUE;
            if (gate) return reply(-2);
            auto current = config();
            if (!active || !active->alive) return reply(-4);
            if (active->epoch != r.epoch || current.generation != r.serial ||
                current.enabled != bool(r.expectedEnabled)) return reply(-1);
            try {
                auto lease = std::make_shared<GateLease>();
                lease->owner = std::move(r.owner); lease->connection = active;
                lease->id = ++nextGateId; lease->epoch = r.epoch; lease->serial = r.serial;
                lease->expectedEnabled = r.expectedEnabled; lease->target = r.target;
                lease->pid = AIBinder_getCallingPid(); lease->digest = r.digest;
                lease->deadline = nowNs() + r.duration; lease->recipient = gateDeathRecipient;
                auto* cookie = new GateDeathCookie{lease, &gateChanged};
                if (AIBinder_linkToDeath(lease->owner.get(), gateDeathRecipient, cookie) != STATUS_OK)
                    return reply(-4); // API33 onUnlinked owns cookie on failure.
                lease->cookie = cookie;
                gate = lease; gateActive.store(true, std::memory_order_release);
                while (gate == lease && !lease->ownerDead && lease->connection->alive &&
                       nowNs() < lease->deadline && !drainedLocked(lease->connection))
                    gateChanged.wait_until(lock, Clock::time_point(std::chrono::nanoseconds(lease->deadline)));
                if (gate != lease || lease->ownerDead || !lease->connection->alive || active != lease->connection) {
                    if (gate == lease) releaseGateLocked();
                    return reply(-4, lease->id);
                }
                if (nowNs() >= lease->deadline) { releaseGateLocked(); return reply(-3, lease->id); }
                current = config();
                if (current.generation != lease->serial || current.enabled != bool(lease->expectedEnabled)) {
                    releaseGateLocked(); return reply(-1, lease->id);
                }
                lease->ready = true;
                return reply(0, lease->id, lease->deadline);
            } catch (const std::bad_alloc&) { return reply(-4); }
        }
        if (!gate) return reply(-6, r.id); // Expired/dead READY writer may still arrive late.
        const auto lease = gate;
        if (r.id != lease->id || r.owner.get() != lease->owner.get() ||
            AIBinder_getCallingPid() != lease->pid || r.epoch != lease->epoch || r.serial != lease->serial ||
            r.expectedEnabled != lease->expectedEnabled || r.target != lease->target || r.digest != lease->digest)
            return reply(-5, r.id);
        const auto current = config();
        if (r.op == 3) {
            const bool unchanged = current.generation == lease->serial && current.enabled == bool(lease->expectedEnabled);
            releaseGateLocked(); return reply(unchanged ? 0 : -6, lease->id);
        }
        const bool confirmed = lease->ready && current.enabled == bool(lease->target) &&
            current.generation != lease->serial;
        releaseGateLocked(); return reply(confirmed ? 0 : -6, lease->id);
    }

    void report() {
        __android_log_print(ANDROID_LOG_INFO, "TakuAiBridge",
            "metrics {\"submitted\":%llu,\"applied\":%llu,\"timeouts\":%llu,\"busy\":%llu,"
            "\"requests\":%llu,\"fallback\":%llu,\"stale\":%llu,"
            "\"cloud_held\":%llu,\"cloud_cache_expired\":%llu,"
            "\"no_service\":%llu,\"mismatch\":%llu,\"error\":%llu,\"deaths\":%llu,"
            "\"copy_in_p50_ms\":%.3f,\"copy_in_p95_ms\":%.3f,"
            "\"dispatch_p50_ms\":%.3f,\"dispatch_p95_ms\":%.3f,"
            "\"roundtrip_p50_ms\":%.3f,\"roundtrip_p95_ms\":%.3f,"
            "\"copy_out_p50_ms\":%.3f,\"copy_out_p95_ms\":%.3f}",
            (unsigned long long)metrics.submitted.load(), (unsigned long long)metrics.applied.load(),
            (unsigned long long)metrics.timeout.load(), (unsigned long long)metrics.busy.load(),
            (unsigned long long)metrics.requests.load(), (unsigned long long)metrics.fallback.load(),
            (unsigned long long)metrics.stale.load(),
            (unsigned long long)metrics.cloudHeld.load(), (unsigned long long)metrics.cloudExpired.load(),
            (unsigned long long)metrics.noService.load(), (unsigned long long)metrics.rejected.load(),
            (unsigned long long)metrics.failed.load(), (unsigned long long)metrics.deaths.load(),
            metrics.copyIn.percentile(50) / 1000.0, metrics.copyIn.percentile(95) / 1000.0,
            metrics.dispatch.percentile(50) / 1000.0, metrics.dispatch.percentile(95) / 1000.0,
            metrics.roundTrip.percentile(50) / 1000.0, metrics.roundTrip.percentile(95) / 1000.0,
            metrics.copyOut.percentile(50) / 1000.0, metrics.copyOut.percentile(95) / 1000.0);
    }

    binder_status_t attach(const AParcel* in, AParcel* out) {
        int32_t version = 0, bytes = 0;
        int64_t epoch = 0;
        AIBinder* raw = nullptr;
        ndk::ScopedFileDescriptor ownedFd;
        if (AParcel_readInt32(in, &version) || AParcel_readInt64(in, &epoch) ||
            AParcel_readStrongBinder(in, &raw)) return STATUS_BAD_VALUE;
        ndk::SpAIBinder processor(raw);
        if (AParcel_readInt32(in, &bytes) || AParcel_readParcelFileDescriptor(in, ownedFd.getR())) return STATUS_BAD_VALUE;
        const int fd = ownedFd.get();
        struct stat st{};
        errno = 0;
        const int statStatus = fd >= 0 ? fstat(fd, &st) : -1;
        const int statError = errno;
        errno = 0;
        // SharedMemory may be an ashmem character device: its fstat size can
        // be zero. libcutils supports both the ashmem ioctl and memfd backend.
        const int actualBytes = fd >= 0 ? ashmem_get_size_region(fd) : -1;
        const int sizeError = errno;
        const bool associated = processor.get() && AIBinder_associateClass(processor.get(), processorClass);
        const int expectedBytes = version == kProtocolVersion ? kPoolBytes :
                version == kStillProtocolVersion ? kStillPoolBytes : 0;
        const bool valid = expectedBytes > 0 && epoch > 0 && bytes == expectedBytes && processor.get() &&
            fd >= 0 && statStatus == 0 && actualBytes == expectedBytes && associated;
        if (!valid) {
            __android_log_print(ANDROID_LOG_WARN, "TakuAiBridge",
                "attach rejected status=-1 version=%d epochPositive=%d declaredBytes=%d hasFd=%d "
                "fstatStatus=%d statBytes=%lld statErrno=%d actualBytes=%d sizeErrno=%d associated=%d",
                version, epoch > 0, bytes, fd >= 0, statStatus, (long long)st.st_size,
                statError, actualBytes, sizeError, associated);
            return AParcel_writeInt32(out, -1);
        }
        // Reject an active configuration lease before mapping/initializing the
        // large pool. Besides avoiding needless work, this preserves a prompt
        // busy result while the lease is still live. Publication rechecks below
        // because a new lease can begin while a valid attachment is preparing.
        {
            std::lock_guard lock(mutex);
            expireGateLocked();
            if (gate) return AParcel_writeInt32(out, -5);
        }
        try {
            auto c = std::make_shared<Connection>();
            c->gateChanged = &gateChanged;
            c->processor = std::move(processor);
            c->epoch = epoch;
            c->protocolVersion = version;
            c->poolBytes = expectedBytes;
            c->frameBytes = expectedBytes / (kSlots * 2);
            c->maxHeight = version == kStillProtocolVersion ? kStillMaxHeight : kMaxHeight;
            c->mapping = mmap(nullptr, c->poolBytes, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
            const int mapError = errno;
            ownedFd.set(-1);
            if (c->mapping == MAP_FAILED) {
                __android_log_print(ANDROID_LOG_WARN, "TakuAiBridge", "attach mmap failed status=-2 bytes=%d errno=%d", actualBytes, mapError);
                return AParcel_writeInt32(out, -2);
            }
            // Fixed native-owned conversion scratch; no mapper pointer ever escapes.
            for (auto& slot : c->slots) slot.i420.resize(kMaxWidth * c->maxHeight * 3 / 2);
            for (auto& cache : c->cloudCaches) cache.pixels.resize(c->frameBytes);
            auto* cookie = new DeathCookie{c, &metrics};
            const auto linked = AIBinder_linkToDeath(c->processor.get(), deathRecipient, cookie);
            // API 33 onUnlinked owns the cookie even if linkToDeath fails.
            if (linked != STATUS_OK) {
                __android_log_print(ANDROID_LOG_WARN, "TakuAiBridge", "attach death-link failed status=-3 binderStatus=%d", linked);
                return AParcel_writeInt32(out, -3);
            }
            c->deathCookie = cookie;
            c->deathRecipient = deathRecipient;
            {
                std::lock_guard lock(mutex);
                expireGateLocked();
                if (gate) return AParcel_writeInt32(out, -5);
                if (active) active->disconnect();
                active = c;
            }
            metrics.attached++;
            __android_log_print(ANDROID_LOG_INFO, "TakuAiBridge",
                "attached protocol=%d slots=3 poolBytes=%d statBytes=%lld actualBytes=%d associated=%d processorDomain=taku_camera_effect",
                version, c->poolBytes, (long long)st.st_size, actualBytes, associated);
            return AParcel_writeInt32(out, 0);
        } catch (const std::bad_alloc&) {
            // RAII closes the received FD and destroys any partial pool/scratch;
            // the previous connection remains active until replacement succeeds.
            __android_log_print(ANDROID_LOG_WARN, "TakuAiBridge", "attach allocation failed status=-4");
            return AParcel_writeInt32(out, -4);
        }
    }

    binder_status_t complete(const AParcel* in) {
        int64_t epoch, seq, generation, copied;
        int32_t index, width, height, format, status;
        int64_t cloudValidUntilNs = 0;
        if (AParcel_readInt64(in, &epoch) || AParcel_readInt32(in, &index) ||
            AParcel_readInt64(in, &seq) || AParcel_readInt64(in, &generation) ||
            AParcel_readInt32(in, &width) || AParcel_readInt32(in, &height) ||
            AParcel_readInt32(in, &format) || AParcel_readInt64(in, &copied) ||
            AParcel_readInt32(in, &status)) return STATUS_BAD_VALUE;
        // The extra field is mandatory only for the opt-in cloud status. Legacy
        // status-0 processors retain exactly their previous Parcel contract.
        if (status == kCloudAppliedStatus && AParcel_readInt64(in, &cloudValidUntilNs))
            return STATUS_BAD_VALUE;
        if (status < 0 || status > kCloudAppliedStatus ||
            AParcel_getDataPosition(in) != AParcel_getDataSize(in)) return STATUS_BAD_VALUE;
        std::shared_ptr<Connection> c;
        { std::lock_guard lock(mutex); c = active; }
        if (!c || !c->alive || epoch != c->epoch || index < 0 || index >= kSlots) { metrics.rejected++; return STATUS_OK; }
        std::lock_guard lock(c->mutex);
        auto& s = c->slots[index];
        if (!c->alive || (s.state != State::Pending && s.state != State::Expired) ||
            s.sequence != seq || s.generation != generation || s.width != width || s.height != height ||
            s.copiedNs != copied || format != 1) { metrics.rejected++; return STATUS_OK; }
        if (s.state == State::Expired) s.state = State::Free;
        else {
            s.status = status;
            // Do not derive freshness from completion/fallback time. Repeated
            // injection of one remote result carries its original hard expiry.
            const int64_t now = nowNs();
            if (status == kCloudAppliedStatus && cloudValidUntilNs > now &&
                cloudValidUntilNs <= now + kCloudHoldNs) s.cloudValidUntilNs = cloudValidUntilNs;
            else if (status == kCloudAppliedStatus) s.status = 3;
            s.state = State::Done;
        }
        c->completed.notify_all();
        gateChanged.notify_all();
        return STATUS_OK;
    }

    binder_status_t detach(const AParcel* in, AParcel* out) {
        int64_t epoch;
        if (AParcel_readInt64(in, &epoch)) return STATUS_BAD_VALUE;
        std::lock_guard lock(mutex);
        if (active && active->epoch == epoch) { active->disconnect(); active.reset(); releaseGateLocked(); }
        return AParcel_writeInt32(out, 0);
    }

    binder_status_t status(AParcel* out) {
        report();
        if (AParcel_writeInt32(out, 0)) return STATUS_BAD_VALUE;
        for (auto* value : {&metrics.submitted, &metrics.applied, &metrics.busy, &metrics.timeout,
                           &metrics.rejected, &metrics.failed, &metrics.deaths, &metrics.attached})
            if (AParcel_writeInt64(out, static_cast<int64_t>(value->load()))) return STATUS_BAD_VALUE;
        for (auto* histogram : {&metrics.copyIn, &metrics.dispatch, &metrics.roundTrip, &metrics.copyOut}) {
            if (AParcel_writeInt64(out, histogram->percentile(50)) ||
                AParcel_writeInt64(out, histogram->percentile(95))) return STATUS_BAD_VALUE;
        }
        for (auto* value : {&metrics.noService, &metrics.requests, &metrics.fallback, &metrics.stale})
            if (AParcel_writeInt64(out, static_cast<int64_t>(value->load()))) return STATUS_BAD_VALUE;
        return STATUS_OK;
    }

    template<class Fill, class Copy>
    bool process(uint32_t width, uint32_t height, int32_t camera, int32_t frame, int32_t stream,
                 Fill fill, Copy copy, bool stillJpeg = false) {
        const int64_t arrival = nowNs();
        const bool arrivalGateHint = gateActive.load(std::memory_order_acquire);
        ActiveCall call; // Destroyed after all per-Connection locks and final copies.
        bool accepted = false;
        FrameTrace trace(width, height, camera, frame, stream, stillJpeg);
        // This synchronous scope outlives the actual mapper/staging copy below.
        // Service completion alone can never produce an applied JPEG proof.
        struct JpegResult {
            bool enabled;
            bool& applied;
            uint32_t width, height;
            int32_t camera, frame, stream;
            int64_t sequence = 0, copied = 0, deadline = 0, finished = 0;
            ~JpegResult() {
                if (enabled) logJpegResult(width, height, camera, frame, stream,
                                          sequence, copied, deadline, applied, finished);
            }
        } jpeg{stillJpeg, accepted, width, height, camera, frame, stream};
        // Arrival precedes admission waiting; no gate budget is added and no
        // HAL/Camera2 scheduling is paused. JPEG keeps only its original v2 budget.
        const int64_t started = arrival;
        Config settings;
        std::shared_ptr<Connection> c;
        bool gateTimedOut = false;
        int64_t frameDeadline = 0;
        {
            std::unique_lock lock(mutex);
            c = active;
            const int64_t deadline = started + (stillJpeg && c && c->protocolVersion == kStillProtocolVersion
                                                ? kStillDeadlineNs : kDeadlineNs);
            frameDeadline = deadline;
            if (trace.enabled) { trace.copied = started; trace.deadline = deadline; }
            const int64_t gateStarted = arrival;
            bool waited = arrivalGateHint;
            for (;;) {
                expireGateLocked();
                if (!gate) break;
                waited = true;
                if (nowNs() >= deadline) { gateTimedOut = true; break; }
                gateChanged.wait_until(lock, Clock::time_point(std::chrono::nanoseconds(std::min(deadline, gate->deadline))));
            }
            if (waited && nowNs() >= deadline) gateTimedOut = true;
            if (trace.enabled && waited) trace.gateWait = std::max<int64_t>(0, nowNs() - gateStarted);
            c = active; settings = config(); // Admission's fresh snapshot under Bridge mutex.
            if (c && cloudInvalidationPending.load(std::memory_order_acquire)) {
                std::lock_guard slotLock(c->mutex);
                if (cloudInvalidationPending.exchange(false, std::memory_order_acq_rel)) c->clearCloud();
            }
            if (!gateTimedOut) { ++activeCalls; call.bridge = this; }
        }
        trace.generation = settings.generation;
        if (c) trace.epoch = c->epoch;
        bool counted = settings.enabled || gateTimedOut;
        struct CompletionMetric {
            Bridge& bridge;
            bool& accepted; bool& counted;
            ~CompletionMetric() {
                if (!counted) return;
                if (!accepted) bridge.metrics.fallback++;
                if (++bridge.metrics.finished % 30 == 0) bridge.report();
            }
        } completion{*this, accepted, counted};
        if (counted) { metrics.requests++; trace.countedRequest = true; }
        if (gateTimedOut) { metrics.timeout++; return trace.decision(false, "switch_gate_timeout"); }
        if (!settings.enabled) {
            if (c) { std::lock_guard lock(c->mutex); c->clearCloud(); }
            // Cloud cleanup can wait after admission's earlier deadline check.
            // Fresh OFF never erases an arrival-budget miss at this final point.
            const int64_t finished = nowNs();
            if (finished >= frameDeadline) {
                counted = true; metrics.requests++; trace.countedRequest = true;
                metrics.timeout++;
                return trace.decision(false, "switch_gate_timeout", finished);
            }
            return trace.decision(false, "disabled", finished);
        }
        if (!width || !height || width > kMaxWidth || height > kStillMaxHeight ||
            (width & 1) || (height & 1) || frame < 0 || stream < 0)
            return trace.decision(false, "invalid_dimensions");
        if (!c || !c->alive) { metrics.noService++; return trace.decision(false, "no_service"); }
        if (height > static_cast<uint32_t>(c->maxHeight)) return trace.decision(false, "unsupported_dimensions");
        int cloudIndex = -1;
        int64_t cloudSegment = 0;
        // A fallback is local and bounded. Its original remote expiry is never
        // advanced, and a changed identity can never recover the old segment.
        auto holdCloud = [&]() {
            if (stillJpeg || cloudIndex < 0) return false;
            const auto current = config();
            if (!c->alive || !current.enabled || current.generation != settings.generation ||
                c->cloudCamera != camera || c->cloudGeneration != settings.generation) {
                c->clearCloud(); return false;
            }
            auto& cache = c->cloudCaches[cloudIndex];
            if (cache.segment != cloudSegment || cache.stream != stream ||
                cache.width != static_cast<int32_t>(width) || cache.height != static_cast<int32_t>(height))
                return false;
            const int64_t now = nowNs();
            if (!cache.validUntilNs) return false;
            if (now >= cache.validUntilNs) {
                c->clearCloudEntry(cache); metrics.cloudExpired++; return false;
            }
            const int64_t deadline = std::min(cache.validUntilNs, now + kCloudCopyBudgetNs);
            const int64_t copyStarted = trace.enabled ? nowNs() : 0;
            const bool copied = copy(cache.pixels.data(), c->slots[0].i420, deadline, settings.generation);
            if (trace.enabled) trace.copyOut += std::max<int64_t>(0, nowNs() - copyStarted);
            if (!copied) return false;
            metrics.applied++; metrics.cloudHeld++; accepted = true;
            return true;
        };
        auto fallback = [&](const char* reason) {
            const bool held = holdCloud();
            return trace.decision(held, held ? "cloud_held" : reason);
        };
        int index = -1;
        {
            std::lock_guard lock(c->mutex);
            c->observeCloudContext(camera, settings.generation);
            if (!stillJpeg) {
                cloudIndex = c->selectCloudStream(stream, width, height);
                cloudSegment = c->cloudCaches[cloudIndex].segment;
            }
            for (int i = 0; i < kSlots; ++i) if (c->slots[i].state == State::Free) { index = i; break; }
            if (index < 0) { metrics.busy++; return fallback("busy"); }
            auto& s = c->slots[index];
            s.state = State::Writing;
            s.sequence = ++sequence;
            s.generation = settings.generation;
            s.width = width; s.height = height; s.camera = camera; s.frame = frame; s.stream = stream;
            s.copiedNs = started;
            s.deadlineNs = frameDeadline;
            s.status = -1;
            s.cloudCacheIndex = cloudIndex; s.cloudSegment = cloudSegment; s.cloudValidUntilNs = 0;
            jpeg.sequence = s.sequence; jpeg.copied = s.copiedNs; jpeg.deadline = s.deadlineNs;
            trace.sequence = s.sequence;
        }
        if (!fill(c->input(index))) {
            std::lock_guard lock(c->mutex); c->slots[index].state = State::Free; metrics.failed++;
            return trace.decision(false, "input_failed");
        }
        const int64_t copyInFinished = nowNs();
        metrics.copyIn.add(copyInFinished - started);
        if (trace.enabled) trace.copyIn = std::max<int64_t>(0, copyInFinished - started);
        {
            std::lock_guard lock(c->mutex);
            if (!c->alive || nowNs() >= c->slots[index].deadlineNs) {
                c->slots[index].state = State::Free; metrics.timeout++;
                return trace.decision(false, c->alive ? "input_timeout" : "disconnected");
            }
            c->slots[index].state = State::Pending;
        }
        {
            std::lock_guard lock(mutex);
            // At most three non-free slots per connection, no unbounded backlog.
            if (!c->alive || active != c || queue.size() >= kSlots) {
                std::lock_guard slotLock(c->mutex); c->slots[index].state = State::Free; metrics.failed++;
                return trace.decision(false, "dispatch_unavailable");
            }
            try {
                queue.emplace_back(c, index);
            } catch (const std::bad_alloc&) {
                // No notification was published. Restore this private slot;
                // CompletionMetric records exactly one original-frame fallback.
                std::lock_guard slotLock(c->mutex);
                c->slots[index].state = State::Free;
                metrics.failed++;
                return trace.decision(false, "queue_allocation_failed");
            }
        }
        metrics.submitted++;
        work.notify_one();
        std::unique_lock lock(c->mutex);
        auto& s = c->slots[index];
        const int64_t waitStarted = trace.enabled ? nowNs() : 0;
        c->completed.wait_until(lock, Clock::time_point(std::chrono::nanoseconds(s.deadlineNs)),
                                 [&] { return !c->alive || s.state == State::Done; });
        if (trace.enabled) {
            trace.wait = std::max<int64_t>(0, nowNs() - waitStarted);
            trace.serviceStatus = s.status;
        }
        const auto current = config();
        // Reserve 5 ms for CPU conversion/copy. Output is never written before
        // matching identity, successful status, configuration and deadline checks.
        if (!c->alive || s.state != State::Done || !current.enabled ||
            current.generation != s.generation || nowNs() + 5000000 >= s.deadlineNs) {
            const char* reason = !c->alive ? "disconnected" :
                !current.enabled || current.generation != s.generation ? "configuration_changed" :
                s.state != State::Done ? "timeout" : "copy_budget_exhausted";
            if (s.state == State::Done) metrics.stale++;
            if (s.state == State::Done) s.state = State::Free;
            else if (s.state == State::Pending) s.state = State::Expired;
            metrics.timeout++;
            return fallback(reason);
        }
        const int64_t roundTripFinished = nowNs();
        metrics.roundTrip.add(roundTripFinished - started);
        if (trace.enabled) trace.roundTrip = std::max<int64_t>(0, roundTripFinished - started);
        if (s.status != 0 && s.status != kCloudAppliedStatus) {
            s.state = State::Free; metrics.failed++; return fallback("service_error");
        }
        const auto copyStarted = nowNs();
        const int64_t outputDeadline = s.status == kCloudAppliedStatus
            ? std::min(s.deadlineNs, s.cloudValidUntilNs) : s.deadlineNs;
        const bool applied = copy(c->output(index), s.i420, outputDeadline, s.generation);
        jpeg.finished = nowNs();
        if (trace.enabled) trace.copyOut = std::max<int64_t>(0, jpeg.finished - copyStarted);
        metrics.copyOut.add(nowNs() - copyStarted);
        s.state = State::Free;
        if (applied) {
            metrics.applied++; accepted = true;
            if (!stillJpeg && s.cloudCacheIndex >= 0 && c->alive &&
                c->cloudCamera == s.camera && c->cloudGeneration == s.generation) {
                auto& cache = c->cloudCaches[s.cloudCacheIndex];
                // Slot+segment identifies one incarnation even when an LRU
                // victim is later reused by the same stream and dimensions.
                if (s.cloudSegment == cache.segment && cache.stream == s.stream &&
                    cache.width == s.width && cache.height == s.height) {
                    if (s.status == kCloudAppliedStatus && s.sequence > cache.sequence &&
                        s.cloudValidUntilNs > nowNs()) {
                        std::memcpy(cache.pixels.data(), c->output(index), size_t(width) * height * 4);
                        cache.sequence = s.sequence;
                        cache.validUntilNs = s.cloudValidUntilNs;
                    } else if (s.status == 0 && s.sequence >= cache.sequence) {
                        // Ordinary success cannot seed a cache, erase a newer
                        // cloud result or invalidate the independent stream.
                        c->clearCloudEntry(cache);
                    }
                }
            }
        } else { metrics.failed++; return fallback("copy_failed"); }
        return trace.decision(applied, "applied", jpeg.finished);
    }

    void worker() {
        for (;;) {
            std::pair<std::shared_ptr<Connection>, int> item;
            {
                std::unique_lock lock(mutex);
                work.wait(lock, [&] { return !queue.empty(); });
                item = std::move(queue.front()); queue.pop_front();
            }
            auto& c = item.first;
            const int index = item.second;
            Slot descriptor;
            {
                std::lock_guard lock(c->mutex);
                auto& s = c->slots[index];
                if (!c->alive || s.state == State::Expired || nowNs() >= s.deadlineNs) {
                    if (s.state == State::Expired) s.state = State::Free;
                    else if (s.state == State::Pending) { s.state = State::Done; s.status = -1; }
                    c->completed.notify_all(); gateChanged.notify_all(); continue;
                }
                descriptor.sequence = s.sequence; descriptor.generation = s.generation;
                descriptor.copiedNs = s.copiedNs; descriptor.deadlineNs = s.deadlineNs;
                descriptor.camera = s.camera; descriptor.frame = s.frame; descriptor.stream = s.stream;
                descriptor.width = s.width; descriptor.height = s.height;
            }
            AParcel* raw = nullptr;
            auto result = AIBinder_prepareTransaction(c->processor.get(), &raw);
            ndk::ScopedAParcel parcel(raw), response;
            auto write32 = [&](int32_t v) { if (result == STATUS_OK) result = AParcel_writeInt32(parcel.get(), v); };
            auto write64 = [&](int64_t v) { if (result == STATUS_OK) result = AParcel_writeInt64(parcel.get(), v); };
            write64(c->epoch); write32(index); write64(descriptor.sequence); write64(descriptor.generation);
            write32(descriptor.camera); write32(descriptor.frame); write32(descriptor.stream);
            write32(descriptor.width); write32(descriptor.height); write32(1); write32(descriptor.width * 4);
            write32(0); write32(0); write64(descriptor.copiedNs); write64(descriptor.deadlineNs);
            if (result == STATUS_OK)
                result = AIBinder_transact(c->processor.get(), 1, parcel.getR(), response.getR(), FLAG_ONEWAY);
            metrics.dispatch.add(nowNs() - descriptor.copiedNs);
            if (result != STATUS_OK) {
                c->disconnect(); metrics.failed++;
                __android_log_print(ANDROID_LOG_WARN, "TakuAiBridge", "processor notify failed status=%d", result);
            }
        }
    }
};
Bridge& bridge() {
    static Bridge* value = [] {
        auto* value = new Bridge;
        existingBridge.store(value, std::memory_order_release);
        return value;
    }();
    return *value;
}
void* create(void* value) { return value; }
void destroy(void*) {}
binder_status_t transact(AIBinder*, transaction_code_t code, const AParcel* in, AParcel* out) {
    const auto uid = AIBinder_getCallingUid();
    const char* sid = AIBinder_getCallingSid ? AIBinder_getCallingSid() : nullptr;
    if (code == 5) {
        const bool debugController = uid == 0 && sid && std::strcmp(sid, kGateControllerSid) == 0;
        const bool pixelBroker = std::strcmp(kAiPropertyName, "sys.taku.camera.ai") == 0 &&
            uid == 1000 && sid && std::strcmp(sid, kPixelBrokerSid) == 0;
        if ((!debugController && !pixelBroker) || AIBinder_getCallingPid() <= 0)
            return STATUS_PERMISSION_DENIED;
    } else if (uid != 0) {
        return STATUS_PERMISSION_DENIED;
    }
    // A root debug shell may control/read metrics, but cannot supply camera
    // pixels from the stock permissive su domain. Both frame operations require
    // the dedicated, binary-policy-audited enforcing processor SID.
    if (code == 1 || code == 2) {
        if (!sid || std::strcmp(sid, kProcessorSid) != 0) return STATUS_PERMISSION_DENIED;
    }
    auto& b = bridge();
    switch (code) {
        case 1: return b.attach(in, out);
        case 2: return b.complete(in);
        case 3: return b.status(out);
        case 4: return b.detach(in, out);
        case 5: return b.controlGate(in, out);
        default: return STATUS_UNKNOWN_TRANSACTION;
    }
}
bool mayWrite(int64_t deadline, int64_t generation) {
    const auto current = config();
    return current.enabled && current.generation == generation && nowNs() + 1000000 < deadline;
}
}  // namespace

AIBinder* createBridgeBinder() {
    static auto* clazz = AIBinder_Class_define(kBridgeDescriptor, create, destroy, transact);
    AIBinder* binder = AIBinder_new(clazz, &bridge());
    if (AIBinder_setRequestingSid) AIBinder_setRequestingSid(binder, true);
    return binder;
}
bool requested() {
    static std::atomic<bool> previous{false};
    const bool enabled = config().enabled;
    auto* b = existingBridge.load(std::memory_order_acquire);
    const bool gated = b && b->gateActive.load(std::memory_order_acquire);
    if (!enabled && b) b->cloudInvalidationPending.store(true, std::memory_order_release);
    if (!enabled && !gated && b) {
        // Best-effort OFF invalidation is also nonblocking here. A concurrent
        // native call/commit must reach process() before any waiting is charged.
        std::unique_lock bridgeLock(b->mutex, std::try_to_lock);
        if (bridgeLock.owns_lock() && b->active) {
            std::unique_lock slotLock(b->active->mutex, std::try_to_lock);
            if (slotLock.owns_lock() && b->cloudInvalidationPending.exchange(false, std::memory_order_acq_rel)) b->active->clearCloud();
        }
    }
    if (previous.exchange(enabled) && !enabled) bridge().report();
    return enabled || gated;
}
void invalidateCloudContinuity() {
    // OFF/replacement hooks must not initialize a Binder worker for a camera
    // that has never enabled the AI path.
    auto* b = existingBridge.load(std::memory_order_acquire);
    if (!b) return;
    std::shared_ptr<Connection> c;
    { std::lock_guard lock(b->mutex); c = b->active; }
    if (c) { std::lock_guard lock(c->mutex); c->clearCloud(); }
}

void invalidateCloudStream(int32_t camera, int32_t stream) {
    if (camera < 0 || stream < 0) return;
    auto* b = existingBridge.load(std::memory_order_acquire);
    if (!b) return;
    std::shared_ptr<Connection> c;
    { std::lock_guard lock(b->mutex); c = b->active; }
    if (!c) return;
    std::lock_guard lock(c->mutex);
    if (c->cloudCamera != camera) return;
    for (auto& cache : c->cloudCaches) {
        if (cache.stream != stream) continue;
        c->clearCloudEntry(cache);
        cache.stream = -1; cache.width = 0; cache.height = 0; cache.lastUse = 0;
    }
}

void logJpegBypass(uint32_t width, uint32_t height, int32_t camera, int32_t frame, int32_t stream) {
    FrameTrace trace(width, height, camera, frame, stream, true);
    if (trace.enabled) trace.generation = config().generation;
    trace.decision(false, "disabled");
    __android_log_print(ANDROID_LOG_INFO, "TakuAiJpeg",
        "{\"event\":\"jpeg_bypass\",\"camera_id\":%d,\"frame_number\":%d,\"stream_id\":%d,"
        "\"width\":%u,\"height\":%u,\"status\":\"bypass\",\"applied\":false}",
        camera, frame, stream, width, height);
}

bool processYuv(const android_ycbcr& layout, uint32_t width, uint32_t height,
                int32_t camera, int32_t frame, int32_t stream, bool stillJpeg) {
    const layout::YuvLayout planes{layout.y, layout.cb, layout.cr,
                                 layout.ystride, layout.cstride, layout.chroma_step};
    if (!layout::validYuvLayout(planes, width, height)) {
        FrameTrace trace(width, height, camera, frame, stream, stillJpeg);
        if (trace.enabled) trace.generation = config().generation;
        trace.decision(false, "invalid_yuv");
        if (stillJpeg) logJpegResult(width, height, camera, frame, stream, 0, 0, 0, false);
        return false;
    }
    return bridge().process(width, height, camera, frame, stream,
        [&](uint8_t* input) {
            return libyuv::Android420ToABGR(static_cast<const uint8_t*>(layout.y), layout.ystride,
                static_cast<const uint8_t*>(layout.cb), layout.cstride,
                static_cast<const uint8_t*>(layout.cr), layout.cstride, layout.chroma_step,
                input, width * 4, width, height) == 0;
        }, [&](const uint8_t* output, std::vector<uint8_t>& scratch, int64_t deadline, int64_t generation) {
            auto* y = scratch.data(); auto* u = y + width * height; auto* v = u + width * height / 4;
            if (libyuv::ABGRToI420(output, width * 4, y, width, u, width / 2, v, width / 2, width, height) ||
                !mayWrite(deadline, generation)) return false;
            for (uint32_t row = 0; row < height; ++row)
                std::memcpy(static_cast<uint8_t*>(layout.y) + row * layout.ystride, y + row * width, width);
            for (uint32_t row = 0; row < height / 2; ++row) for (uint32_t col = 0; col < width / 2; ++col) {
                static_cast<uint8_t*>(layout.cb)[row * layout.cstride + col * layout.chroma_step] = u[row * (width / 2) + col];
                static_cast<uint8_t*>(layout.cr)[row * layout.cstride + col * layout.chroma_step] = v[row * (width / 2) + col];
            }
            return true;
        }, stillJpeg);
}
bool processRgba(void* data, size_t stride, size_t capacity, uint32_t width, uint32_t height,
                 int32_t camera, int32_t frame, int32_t stream) {
    if (!data || !width || !height || stride < size_t(width) * 4 || stride > (1u << 24) ||
        size_t(height - 1) * stride + size_t(width) * 4 > capacity) {
        FrameTrace trace(width, height, camera, frame, stream, false);
        if (trace.enabled) trace.generation = config().generation;
        return trace.decision(false, "invalid_rgba");
    }
    return bridge().process(width, height, camera, frame, stream,
        [&](uint8_t* input) {
            for (uint32_t row = 0; row < height; ++row)
                std::memcpy(input + row * width * 4, static_cast<uint8_t*>(data) + row * stride, width * 4);
            return true;
        }, [&](const uint8_t* output, std::vector<uint8_t>&, int64_t deadline, int64_t generation) {
            if (!mayWrite(deadline, generation)) return false;
            for (uint32_t row = 0; row < height; ++row)
                std::memcpy(static_cast<uint8_t*>(data) + row * stride, output + row * width * 4, width * 4);
            return true;
        });
}
}  // namespace taku::camera::ai
