#pragma once

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <string>
#include <unistd.h>
#include <unordered_map>
#include <vector>

#include "live_settings.h"
#include "platform.h"

namespace nx::nvn::hud {

using namespace nx::vk;

constexpr uint32_t kSlots = 128;
constexpr int kMaxCores = 8;

struct State {
    VkPhysicalDevice physical = VK_NULL_HANDLE;
    bool budget = false;
    float period = 0.0f;
    std::atomic<bool> gpu_on{false};
    std::atomic<uint64_t> busy_ns{0};
    std::mutex gmu;
    VkQueryPool pool = VK_NULL_HANDLE;
    bool gpu_failed = false;
    uint32_t next_slot = 0;
    bool armed[kSlots] = {};
    uint64_t armed_at[kSlots] = {};
    std::unordered_map<VkCommandBuffer, uint32_t> open;
    uint64_t last_ns = 0;
    uint64_t prev_idle[kMaxCores] = {};
    bool idle_ok = false;
    uint64_t prev_ticks = 0;
    int gpu_pct = 0, vram_mb = -1, ram_pct = 0, app_mb = 0, avg_pct = 0;
    int core_pct[kMaxCores] = {};
    int cores = 0;
};

inline State& st() {
    static State s;
    return s;
}

inline uint64_t now_ns() {
    return uint64_t(std::chrono::duration_cast<std::chrono::nanoseconds>(
                        std::chrono::steady_clock::now().time_since_epoch())
                        .count());
}

inline int cap(int v, int hi) { return v < 0 ? 0 : v > hi ? hi : v; }

inline void set_budget(bool on) { st().budget = on; }

inline void set_physical(VkPhysicalDevice p) {
    State& s = st();
    s.physical = p;
    VkPhysicalDeviceProperties pp{};
    p_vkGetPhysicalDeviceProperties(p, &pp);
    s.period = pp.limits.timestampPeriod;
}

inline bool read_u64(const char* path, uint64_t& v) {
    FILE* f = std::fopen(path, "r");
    if (!f) return false;
    unsigned long long x = 0;
    int n = std::fscanf(f, "%llu", &x);
    std::fclose(f);
    if (n != 1) return false;
    v = x;
    return true;
}

inline bool cpu_idle_us(int cpu, uint64_t& total) {
    total = 0;
    bool any = false;
    for (int k = 0; k < 16; k++) {
        char path[96];
        std::snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d/cpuidle/state%d/time", cpu, k);
        uint64_t v = 0;
        if (!read_u64(path, v)) break;
        total += v;
        any = true;
    }
    return any;
}

inline bool proc_ticks(uint64_t& t) {
    FILE* f = std::fopen("/proc/self/stat", "r");
    if (!f) return false;
    char buf[1024];
    size_t n = std::fread(buf, 1, sizeof buf - 1, f);
    std::fclose(f);
    buf[n] = 0;
    const char* p = std::strrchr(buf, ')');
    if (!p) return false;
    unsigned long ut = 0, sy = 0;
    if (std::sscanf(p + 1, " %*c %*d %*d %*d %*d %*d %*u %*lu %*lu %*lu %*lu %lu %lu", &ut, &sy) != 2) return false;
    t = uint64_t(ut) + uint64_t(sy);
    return true;
}

inline bool meminfo(uint64_t& total, uint64_t& avail) {
    FILE* f = std::fopen("/proc/meminfo", "r");
    if (!f) return false;
    char line[128];
    total = avail = 0;
    while (std::fgets(line, sizeof line, f)) {
        unsigned long long v = 0;
        if (std::sscanf(line, "MemTotal: %llu", &v) == 1) total = v;
        else if (std::sscanf(line, "MemAvailable: %llu", &v) == 1) avail = v;
    }
    std::fclose(f);
    return total > 0;
}

inline int app_mb_read() {
    const char* files[2] = {"/proc/self/smaps_rollup", "/proc/self/status"};
    const char* keys[2] = {"Pss: %llu", "VmRSS: %llu"};
    for (int i = 0; i < 2; i++) {
        FILE* f = std::fopen(files[i], "r");
        if (!f) continue;
        char line[160];
        unsigned long long v = 0;
        bool got = false;
        while (std::fgets(line, sizeof line, f))
            if (std::sscanf(line, keys[i], &v) == 1) {
                got = true;
                break;
            }
        std::fclose(f);
        if (got) return int(std::min<unsigned long long>(v >> 10, 99999));
    }
    return 0;
}

inline int vram_read(State& s) {
    if (!s.budget || !s.physical || !p_vkGetPhysicalDeviceMemoryProperties2) return -1;
    VkPhysicalDeviceMemoryBudgetPropertiesEXT b{};
    b.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MEMORY_BUDGET_PROPERTIES_EXT;
    VkPhysicalDeviceMemoryProperties2 mp{};
    mp.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MEMORY_PROPERTIES_2;
    mp.pNext = &b;
    p_vkGetPhysicalDeviceMemoryProperties2(s.physical, &mp);
    uint64_t sum = 0;
    for (uint32_t i = 0; i < mp.memoryProperties.memoryHeapCount && i < VK_MAX_MEMORY_HEAPS; i++)
        if (mp.memoryProperties.memoryHeaps[i].flags & VK_MEMORY_HEAP_DEVICE_LOCAL_BIT) sum += b.heapUsage[i];
    return int(std::min<uint64_t>(sum >> 20, 99999));
}

inline void gpu_begin(VkDevice d, VkCommandBuffer cb) {
    State& s = st();
    if (!s.gpu_on.load(std::memory_order_relaxed) || s.gpu_failed || s.period <= 0.0f) return;
    std::lock_guard<std::mutex> lock(s.gmu);
    if (!s.pool) {
        VkQueryPoolCreateInfo ci{};
        ci.sType = VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO;
        ci.queryType = VK_QUERY_TYPE_TIMESTAMP;
        ci.queryCount = kSlots * 2;
        if (p_vkCreateQueryPool(d, &ci, nullptr, &s.pool) != VK_SUCCESS) {
            s.pool = VK_NULL_HANDLE;
            s.gpu_failed = true;
            return;
        }
    }
    uint32_t slot = s.next_slot++ % kSlots;
    if (s.armed[slot]) return;
    p_vkCmdResetQueryPool(cb, s.pool, slot * 2, 2);
    p_vkCmdWriteTimestamp(cb, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, s.pool, slot * 2);
    s.open[cb] = slot;
}

inline void gpu_end(VkCommandBuffer cb) {
    State& s = st();
    if (!s.pool) return;
    std::lock_guard<std::mutex> lock(s.gmu);
    auto it = s.open.find(cb);
    if (it == s.open.end()) return;
    uint32_t slot = it->second;
    s.open.erase(it);
    p_vkCmdWriteTimestamp(cb, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, s.pool, slot * 2 + 1);
    s.armed[slot] = true;
    s.armed_at[slot] = now_ns();
}

inline void gpu_poll(VkDevice d) {
    State& s = st();
    std::lock_guard<std::mutex> lock(s.gmu);
    if (!s.pool) return;
    const uint64_t now = now_ns();
    for (uint32_t i = 0; i < kSlots; i++) {
        if (!s.armed[i]) continue;
        uint64_t r[4] = {};
        p_vkGetQueryPoolResults(d, s.pool, i * 2, 2, sizeof r, r, 16,
                                VK_QUERY_RESULT_64_BIT | VK_QUERY_RESULT_WITH_AVAILABILITY_BIT);
        if (r[1] && r[3]) {
            if (r[2] > r[0]) s.busy_ns += uint64_t(double(r[2] - r[0]) * double(s.period));
            s.armed[i] = false;
        } else if (now - s.armed_at[i] > 3000000000ull) {
            s.armed[i] = false;
        }
    }
}

inline void sample(bool gpu, bool vram, bool ram, bool app, bool cpu) {
    State& s = st();
    const uint64_t now = now_ns();
    if (s.last_ns && now - s.last_ns < 1000000000ull) return;
    const uint64_t wall = s.last_ns ? now - s.last_ns : 0;
    s.last_ns = now;
    long n = sysconf(_SC_NPROCESSORS_CONF);
    s.cores = int(n < 1 ? 1 : n > kMaxCores ? kMaxCores : n);
    if (gpu) {
        uint64_t busy = s.busy_ns.exchange(0);
        if (wall) s.gpu_pct = cap(int(busy * 100 / wall), 99);
    }
    if (vram) s.vram_mb = vram_read(s);
    if (ram) {
        uint64_t t = 0, a = 0;
        if (meminfo(t, a)) s.ram_pct = cap(int((t - std::min(a, t)) * 100 / t), 99);
    }
    if (app) s.app_mb = app_mb_read();
    if (!cpu) return;
    uint64_t idle[kMaxCores] = {};
    bool ok = true;
    for (int i = 0; i < s.cores; i++)
        if (!cpu_idle_us(i, idle[i])) {
            ok = false;
            break;
        }
    if (ok) {
        if (s.idle_ok && wall) {
            const uint64_t wall_us = wall / 1000;
            int sum = 0;
            for (int i = 0; i < s.cores; i++) {
                uint64_t di = idle[i] >= s.prev_idle[i] ? idle[i] - s.prev_idle[i] : 0;
                int busy = di >= wall_us ? 0 : int(100 - di * 100 / wall_us);
                s.core_pct[i] = cap(busy, 99);
                sum += s.core_pct[i];
            }
            s.avg_pct = sum / s.cores;
        }
        std::memcpy(s.prev_idle, idle, sizeof idle);
        s.idle_ok = true;
        return;
    }
    s.idle_ok = false;
    uint64_t t = 0;
    if (!proc_ticks(t)) return;
    if (s.prev_ticks && wall) {
        double secs = double(t - s.prev_ticks) / double(sysconf(_SC_CLK_TCK));
        int p = cap(int(secs / (double(wall) / 1e9) / s.cores * 100.0), 99);
        s.avg_pct = p;
        for (int i = 0; i < s.cores; i++) s.core_pct[i] = p;
    }
    s.prev_ticks = t;
}

struct Cell {
    uint8_t g;
    int c;
};

inline void put(std::vector<Cell>& v, int& cell, char ch) {
    uint8_t g = 0;
    if (ch >= '0' && ch <= '9') g = uint8_t(15 + (ch - '0'));
    else if (ch == 'G') g = 25;
    else if (ch == 'C') g = 26;
    else if (ch == 'V') g = 27;
    else if (ch == 'M') g = 28;
    else if (ch == 'R') g = 6;
    if (g) v.push_back({g, cell});
    cell += 6;
}

inline std::string num(int v) {
    char b[16];
    std::snprintf(b, sizeof b, "%d", v);
    return b;
}

inline size_t emit_overlay(nx::plat::OverlayShape* shapes, size_t count, size_t max, float aspect, VkDevice d) {
    State& s = st();
    auto flag = [](const char* k) {
        std::string e = nx::plat::live_env(k);
        return !e.empty() && e[0] == '1';
    };
    const bool gpu = flag("NX_STAT_GPU"), vram = flag("NX_STAT_VRAM"), ram = flag("NX_STAT_RAM"),
               app = flag("NX_STAT_APP");
    const std::string mode = nx::plat::live_env("NX_STAT_CPU");
    const bool cpu = mode == "avg" || mode == "sep" || mode == "little" || mode == "big" || mode == "prime";
    s.gpu_on.store(gpu, std::memory_order_relaxed);
    if (!gpu && !vram && !ram && !app && !cpu) return count;
    if (gpu) gpu_poll(d);
    sample(gpu, vram, ram, app, cpu);
    const int n = s.cores ? s.cores : kMaxCores;

    std::vector<std::string> lines;
    if (gpu) lines.push_back("G" + num(s.gpu_pct));
    if (vram && s.vram_mb >= 0) lines.push_back("V" + num(s.vram_mb));
    if (ram) lines.push_back("R" + num(s.ram_pct));
    if (app) lines.push_back("M" + num(s.app_mb));
    if (cpu) {
        int lo = 0, hi = n - 1;
        bool avg = mode == "avg";
        if (mode == "little") lo = 0, hi = std::min(3, n - 1);
        else if (mode == "big") lo = 4, hi = std::min(6, n - 1);
        else if (mode == "prime") lo = hi = n - 1;
        if (lo > hi) avg = true;
        if (avg) {
            lines.push_back("C" + num(s.avg_pct));
        } else {
            std::string l = "C";
            for (int i = lo; i <= hi; i++) l += " " + num(s.core_pct[i]);
            lines.push_back(l);
        }
    }

    const float r = 0.03f, pitch = 0.036f, y0 = 0.095f, x_left = 0.175f;
    for (size_t li = 0; li < lines.size(); li++) {
        std::vector<Cell> cells;
        int cell = 0;
        for (char ch : lines[li]) {
            if (ch == ' ') cell += 6;
            else put(cells, cell, ch);
        }
        const float y = y0 + pitch * float(li);
        for (size_t i = 0; i < cells.size() && count < max; i++) {
            const bool pair = i + 1 < cells.size() && cells[i + 1].c == cells[i].c + 6;
            const uint32_t label = pair ? (uint32_t(cells[i].g) | uint32_t(cells[i + 1].g) << 5) : uint32_t(cells[i].g);
            const float center = float(cells[i].c) + (pair ? 5.5f : 2.5f);
            const float x = x_left + center * 0.1f * r / aspect;
            shapes[count++] = {x, y, r, 0.0f, label};
            if (pair) i++;
        }
    }
    return count;
}

}  // namespace nx::nvn::hud
