// Copy into upload memory (the ring, the buffer cache's blocks): host-visible coherent memory is write-combined, so
// the copy fills whole 64-byte lines in order, from a 64-byte aligned destination, with 32-byte paired stores.
// NX_FAST_COPY=0: plain memcpy.
#pragma once

#include <cstddef>
#include <cstdint>
#include <cstdlib>
#include <cstring>

namespace nx::nvn {

inline bool upload_copy_fast() {
    static const bool fast = !(std::getenv("NX_FAST_COPY") && std::getenv("NX_FAST_COPY")[0] == '0');
    return fast;
}

inline void upload_copy(void* dst, const void* src, size_t n) {
#if defined(__aarch64__)
    if (!upload_copy_fast() || n < 256) {
        std::memcpy(dst, src, n);
        return;
    }
    auto* d = static_cast<uint8_t*>(dst);
    auto* s = static_cast<const uint8_t*>(src);
    const size_t head = (64 - (reinterpret_cast<uintptr_t>(d) & 63)) & 63;
    if (head) {
        std::memcpy(d, s, head);
        d += head, s += head, n -= head;
    }
    for (; n >= 64; n -= 64, d += 64, s += 64) {
        asm volatile(
            "prfm pldl1strm, [%1, #320]\n\t"
            "ldp q0, q1, [%1]\n\t"
            "ldp q2, q3, [%1, #32]\n\t"
            "stp q0, q1, [%0]\n\t"
            "stp q2, q3, [%0, #32]\n\t"
            :
            : "r"(d), "r"(s)
            : "memory", "v0", "v1", "v2", "v3");
    }
    if (n) std::memcpy(d, s, n);
#else
    std::memcpy(dst, src, n);
#endif
}

}  // namespace nx::nvn
