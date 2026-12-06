// Where the frame's time goes (on with Debug mode, NX_DEBUG=1: the timers cost CPU on every draw; NX_IMPACT=0 or 1
// overrides it). Scopes time the replay thread's work by category,
// exclusive of nested scopes (a buffer copy inside a descriptor-set build counts as the copy). nvn_vk.cpp's log_timing
// prints each category as ms per frame and as a share of the frame, heaviest first.
#pragma once
#include <atomic>
#include <cstdint>
#include <cstdlib>

#include "platform.h"

namespace nx::nvn::impact {

enum Cat : uint8_t {
    kVertexCopy, kIndexCopy, kBlockCopy, kOtherCopy, kHostScratch, kTextureUpload, kDescSets, kDrawRecord, kGather, kPipelineLookup, kVkCommands, kCats
};
inline constexpr const char* kNames[kCats] = {"vertex buffer copies", "index buffer copies", "uniform/storage copies",
                                              "other buffer copies", "host scratch uniforms", "texture uploads",
                                              "descriptor sets", "draw recording (rest)", "draw: gather textures",
                                              "draw: pipeline lookup", "draw: Vulkan commands"};

struct Totals {
    std::atomic<uint64_t> ns[kCats]{}, calls[kCats]{}, bytes[kCats]{};
};
inline Totals g_totals;
inline std::atomic<uint64_t> g_shadow_seen{0}, g_shadow_skipped{0}, g_draws{0}, g_bloom_skipped{0};

inline bool debug_mode() {
    static const bool on = [] {
        const char* e = std::getenv("NX_DEBUG");
        return e && e[0] == '1';
    }();
    return on;
}

inline bool enabled() {
    static const bool on = [] {
        const char* e = std::getenv("NX_IMPACT");
        return e && e[0] ? e[0] == '1' : debug_mode();
    }();
    return on;
}

struct Scope {
    Cat cat;
    uint64_t start = 0, acc = 0, bytes = 0;
    Scope* parent = nullptr;
    inline static thread_local Scope* top = nullptr;
    explicit Scope(Cat c) : cat(c) {
        if (!enabled()) return;
        start = plat::monotonic_ns();
        parent = top;
        if (parent) parent->acc += start - parent->start;
        top = this;
    }
    ~Scope() {
        if (!start) return;
        const uint64_t now = plat::monotonic_ns();
        g_totals.ns[cat].fetch_add(acc + (now - start), std::memory_order_relaxed);
        g_totals.calls[cat].fetch_add(1, std::memory_order_relaxed);
        if (bytes) g_totals.bytes[cat].fetch_add(bytes, std::memory_order_relaxed);
        top = parent;
        if (parent) parent->start = now;
    }
    void copied(uint64_t b) { bytes += b; }
    Scope(const Scope&) = delete;
    Scope& operator=(const Scope&) = delete;
};

}  // namespace nx::nvn::impact
