// Per-submit upload reuse (docs/nvn/DEBUG.md #30). A draw's buffers are copied from guest memory into the upload
// ring when it is replayed; the same camera block, scene constants and vertex buffers were copied again for every
// draw that bound them (~130 KB per draw, 50-70 MB per frame). Within one submit guest memory only changes through
// inline uniform updates (UpdateUniformBuffer, which invalidates what it overlaps) and compute results (ranges a
// dispatch writes are read from their written copy, nvn_written.cpp, and invalidated here): a copy made once can
// serve every later draw of the submit that binds the same bytes.
#include <algorithm>
#include <array>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <map>
#include <unordered_map>
#include <vector>

#include "nvn_draw_state.h"
#include "nvn_impact.h"
#include "nvn_upload_copy.h"

namespace nx::nvn {
uint64_t hash_memory(const uint8_t* p, uint64_t size);  // nvn_sampler.cpp
}

namespace nx::nvn::replay {

namespace {

struct Entry {
    uint64_t size = 0, padded = 0;
    Upload upload;
};
// By host address; several sizes of one address are rare, so the latest one is kept.
std::map<const uint8_t*, Entry> g_copies;
uint64_t g_saved = 0, g_copied = 0, g_contained = 0;

// In front of the map (a tree walk per bound buffer of every draw, and most are hits): a slot per address hash with a
// copy of that address's entry in g_copies. A slot of the current generation always equals the map's entry: both are
// written together, dedup_invalidate clears the slot of each entry it erases, dedup_reset starts a new generation.
struct Front {
    const uint8_t* p = nullptr;
    uint64_t generation = 0;
    Entry entry;
};
Front g_front[1024];
uint64_t g_generation = 1;
uint64_t g_invalidations = 0;
Front& front_of(const uint8_t* p) { return g_front[(uintptr_t(p) >> 4 ^ uintptr_t(p) >> 14) & 1023]; }

// NX_UPLOAD_STATS: bytes copied per kind, and of those the bytes equal to the last copy of the same address and size.
struct KindStats {
    uint64_t copies = 0, bytes = 0, same = 0, sampled = 0;  // same / sampled: only a 1 in 8 sample of addresses is hashed
};
KindStats g_kind[kUploadKinds];
std::unordered_map<const uint8_t*, std::pair<uint64_t, uint64_t>> g_last_hash;  // address -> (size, hash)
struct VertexSource {
    uint64_t bytes = 0, copies = 0, size = 0;
};
std::unordered_map<const uint8_t*, VertexSource> g_vertex_by_addr;

bool upload_stats_on() {
    static const bool on = [] {  // on with Debug mode (it hashes a share of every copy); NX_UPLOAD_STATS=0 or 1 overrides
        const char* e = std::getenv("NX_UPLOAD_STATS");
        return e && e[0] ? e[0] == '1' : impact::debug_mode();
    }();
    return on;
}

void count_copy(const uint8_t* p, uint64_t size) {
    KindStats& k = g_kind[g_upload_kind < kUploadKinds ? g_upload_kind : kUploadOther];
    k.copies++, k.bytes += size;
    if (((uintptr_t(p) >> 4) & 7) == 0) {  // the same addresses every time, so "same as the last copy" stays valid
        const uint64_t h = hash_memory(p, size);
        auto& last = g_last_hash[p];
        if (last.first == size && last.second == h) k.same += size;
        last = {size, h};
        k.sampled += size;
    }
    if (g_upload_kind == kUploadVertex) {  // which vertex buffers the bytes come from (top list in dedup_log)
        auto& v = g_vertex_by_addr[p];
        v.bytes += size, v.copies++, v.size = size;
    }
}


// A vertex or index range that lies inside a copy made earlier in this submit (another pass over the same mesh, or a
// mesh sharing a pool, asks for a different start or end): the same bytes at an offset into that copy. Guest buffers
// only (a host-side block at a reused stack address must not match). NX_NO_CONTAIN=1 turns it off.
bool find_contained(const uint8_t* p, uint64_t size, uint64_t align, Upload& out) {
    static const bool off = std::getenv("NX_NO_CONTAIN") != nullptr;
    if (off || g_copies.empty()) return false;
    auto it = g_copies.upper_bound(p);
    for (int n = 0; n < 8 && it != g_copies.begin(); n++) {
        --it;
        const uint64_t d = uint64_t(p - it->first);
        if (d > (64ull << 20)) break;
        const Entry& c = it->second;
        if (d + size <= c.size && (c.upload.offset + d) % align == 0) {
            out = {c.upload.buffer, c.upload.offset + d, c.upload.ptr + d};
            return true;
        }
    }
    return false;
}

}  // namespace

UploadKind g_upload_kind = kUploadOther;

Upload dedup_upload(const uint8_t* p, uint64_t size, uint64_t padded, uint64_t align) {
    impact::Scope imp(g_upload_kind == kUploadVertex  ? impact::kVertexCopy
                      : g_upload_kind == kUploadIndex ? impact::kIndexCopy
                      : g_upload_kind == kUploadBlock ? impact::kBlockCopy
                                                      : impact::kOtherCopy);
    if (!p || !size) {
        Upload u = upload_alloc_at(kRingDedup, padded, align);
        std::memset(u.ptr, 0, padded);
        return u;
    }
    frame_guest_read(p, size, kReadDedup);  // deferred write-backs over these bytes land first (nvn_frames.cpp)
    static const bool off = std::getenv("NX_NO_DEDUP") != nullptr;  // bisecting: a fresh copy every time
    Front& f = front_of(p);
    const Entry* e = nullptr;
    if (!off && f.generation == g_generation && f.p == p) {
        e = &f.entry;  // the map's entry for p
    } else if (auto it = off ? g_copies.end() : g_copies.find(p); it != g_copies.end()) {
        f = {p, g_generation, it->second};
        e = &f.entry;
    }
    if (e && e->size == size && e->padded == padded && e->upload.offset % align == 0) {
        g_saved += padded;
        return e->upload;
    }
    Upload u;
    if (!off && (g_upload_kind == kUploadVertex || g_upload_kind == kUploadIndex) && find_contained(p, size, align, u)) {
        g_saved += padded, g_contained += padded;
        if (auto ex = g_copies.find(p); ex == g_copies.end() || ex->second.size < size) {
            g_copies[p] = {size, padded, u};  // later draws of this range hit the exact lookup
            f = {p, g_generation, {size, padded, u}};
        }
        return u;
    }
    if (g_upload_kind != kUploadOther && g_upload_kind != kUploadVertex &&
        cache_upload(p, size, padded, align, u)) {  // nvn_buffer_cache.cpp
        g_copies[p] = {size, padded, u};
        f = {p, g_generation, {size, padded, u}};
        return u;
    }
    u = upload_alloc_at(kRingDedup, padded, align);
    imp.copied(padded);
    nx::nvn::upload_copy(u.ptr, p, size);
    if (padded > size) std::memset(u.ptr + size, 0, padded - size);
    if (upload_stats_on()) count_copy(p, size);
    g_copies[p] = {size, padded, u};
    f = {p, g_generation, {size, padded, u}};
    g_copied += padded;
    return u;
}

void dedup_reset() { g_copies.clear(), g_generation++; }

uint64_t dedup_epoch() { return g_generation + g_invalidations; }

void dedup_invalidate(const uint8_t* p, uint64_t size) {
    g_invalidations++;
    // Entries starting before p may still reach into it: look back over the few that can.
    auto it = g_copies.lower_bound(p + size);
    while (it != g_copies.begin()) {
        --it;
        if (it->first + it->second.size <= p) {
            if (p - it->first > (64ll << 20)) break;  // nothing larger than 64 MB is copied
            continue;
        }
        if (Front& f = front_of(it->first); f.p == it->first) f.generation = 0;
        it = g_copies.erase(it);
    }
}

// c[0], the NVN driver's constants, as far as shaders read them (docs/nvn/TRANSLATOR.md): buffer descriptors
// {u64 GPU address; u32 size} of what is bound, which compute shaders search to find the buffer an address falls in
// (they wrote garbage with a zero table), and the maximum point size.
std::array<uint8_t, 0x1000> driver_constants(ShaderStage stage, int st) {
    std::array<uint8_t, 0x1000> c0{};
    auto put = [&](uint32_t at, const Range& r) {
        if (at + 12 > c0.size()) return;
        std::memcpy(c0.data() + at, &r.address, 8);
        uint32_t size = uint32_t(std::min<uint64_t>(r.size, 0xFFFFFFFFu));
        std::memcpy(c0.data() + at + 8, &size, 4);
    };
    if (stage == ShaderStage::Compute) {
        for (int n = 0; n < 16; n++) put(0x210 + 0x10 * n, g_state.uniforms[st][n]);
        for (int n = 0; n < 16; n++) put(0x310 + 0x10 * n, g_state.storage[st][n]);
    } else {
        int hw = stage == ShaderStage::Fragment ? 4 : 0;  // Maxwell stage numbers: vertex 0, fragment 4
        for (int n = 0; n < 16; n++) put(0x110 + 0x100 * hw + 0x10 * n, g_state.storage[st][n]);
        float max_point = 64.0f;
        std::memcpy(c0.data() + 0x610, &max_point, 4);
    }
    return c0;
}

void dedup_log() {
    static bool said = false;
    if (!said && impact::debug_mode()) said = true, log("nvn: upload copy: %s", nx::nvn::upload_copy_fast() ? "64-byte lines (NX_FAST_COPY=0 for memcpy)" : "memcpy");
    if (g_copied + g_saved)
        log("nvn: uploads copied %.1f MB, reused %.1f MB (%.1f MB inside an earlier copy)", double(g_copied) / 1e6,
            double(g_saved) / 1e6, double(g_contained) / 1e6);
    g_copied = g_saved = g_contained = 0;
    static const char* names[kUploadKinds] = {"other", "vertex", "index", "uniform/storage"};
    for (int k = 0; k < kUploadKinds; k++) {
        KindStats& s = g_kind[k];
        if (s.copies)
            log("nvn: uploads of %s: %llu copies, %.1f MB, %.0f%% the same as their last copy (sampled)", names[k],
                (unsigned long long)s.copies, double(s.bytes) / 1e6,
                s.sampled ? 100.0 * double(s.same) / double(s.sampled) : 0.0);
        s = {};
    }
    if (!g_vertex_by_addr.empty()) {
        std::vector<std::pair<const uint8_t*, VertexSource>> top(g_vertex_by_addr.begin(), g_vertex_by_addr.end());
        std::sort(top.begin(), top.end(), [](const auto& x, const auto& y) { return x.second.bytes > y.second.bytes; });
        for (size_t k = 0; k < top.size() && k < 8; k++)
            log("nvn: vertex source #%zu at %llx: %.1f MB in %llu copies (last %llu bytes)", k,
                (unsigned long long)uintptr_t(top[k].first), double(top[k].second.bytes) / 1e6,
                (unsigned long long)top[k].second.copies, (unsigned long long)top[k].second.size);
        log("nvn: vertex sources: %zu addresses", top.size());
        g_vertex_by_addr.clear();
    }
}

}  // namespace nx::nvn::replay
