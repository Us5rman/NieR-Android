#pragma once

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <string>
#include <dirent.h>
#include <unistd.h>
#include <unordered_map>
#include <vector>

#include "live_settings.h"
#include "platform.h"

namespace nx::nvn::hud {

using namespace nx::vk;

constexpr uint32_t kSlots = 128;
constexpr int kMaxCores = 8;

// Frames the game finished and handed to gpu_present, shown or not (nvn_vk.cpp): "rendered"; the frames that reach the
// screen are "shown" (counted by fps_tick, once per overlay).
inline std::atomic<uint64_t> g_rendered{0};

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
    std::unordered_map<int, uint64_t> thread_ticks;  // tid -> utime+stime at the last sample
    int hot_pct = 0;                                 // the busiest thread of the game, % of one core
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

inline std::atomic<uint64_t> g_alloc_bytes{0};
inline std::mutex g_alloc_mu;
inline std::unordered_map<VkDeviceMemory, uint64_t>& alloc_map() {
    static std::unordered_map<VkDeviceMemory, uint64_t> m;
    return m;
}
inline PFN_vkAllocateMemory g_real_alloc = nullptr;
inline PFN_vkFreeMemory g_real_free = nullptr;

inline VkResult VKAPI_CALL counted_alloc(VkDevice d, const VkMemoryAllocateInfo* ai, const VkAllocationCallbacks* cb,
                                         VkDeviceMemory* m) {
    VkResult r = g_real_alloc(d, ai, cb, m);
    if (r == VK_SUCCESS && ai && m && *m) {
        std::lock_guard<std::mutex> lock(g_alloc_mu);
        alloc_map()[*m] = ai->allocationSize;
        g_alloc_bytes += ai->allocationSize;
    }
    return r;
}

inline void VKAPI_CALL counted_free(VkDevice d, VkDeviceMemory m, const VkAllocationCallbacks* cb) {
    if (m) {
        std::lock_guard<std::mutex> lock(g_alloc_mu);
        auto it = alloc_map().find(m);
        if (it != alloc_map().end()) {
            g_alloc_bytes -= it->second;
            alloc_map().erase(it);
        }
    }
    g_real_free(d, m, cb);
}

inline void hook_memory() {
    if (g_real_alloc || !p_vkAllocateMemory || !p_vkFreeMemory) return;
    g_real_alloc = p_vkAllocateMemory;
    g_real_free = p_vkFreeMemory;
    p_vkAllocateMemory = counted_alloc;
    p_vkFreeMemory = counted_free;
}

inline int vram_read(State& s) {
    if (g_real_alloc) return int(std::min<uint64_t>(g_alloc_bytes.load() >> 20, 99999));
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

// The busiest thread of the process over the last sample, in % of one core. An average over all cores hides a game
// that is held back by one thread (15% on eight cores is one thread at 100%).
inline void sample_threads(State& s, uint64_t wall) {
    DIR* d = opendir("/proc/self/task");
    if (!d) return;
    std::unordered_map<int, uint64_t> now_ticks;
    uint64_t best = 0;
    while (dirent* e = readdir(d)) {
        const int tid = std::atoi(e->d_name);
        if (tid <= 0) continue;
        char path[64];
        std::snprintf(path, sizeof path, "/proc/self/task/%d/stat", tid);
        FILE* f = std::fopen(path, "r");
        if (!f) continue;
        char buf[512];
        size_t n = std::fread(buf, 1, sizeof buf - 1, f);
        std::fclose(f);
        buf[n] = 0;
        const char* p = std::strrchr(buf, ')');
        unsigned long ut = 0, sy = 0;
        if (!p || std::sscanf(p + 1, " %*c %*d %*d %*d %*d %*d %*u %*lu %*lu %*lu %*lu %lu %lu", &ut, &sy) != 2) continue;
        const uint64_t t = uint64_t(ut) + uint64_t(sy);
        now_ticks[tid] = t;
        auto it = s.thread_ticks.find(tid);
        if (it != s.thread_ticks.end() && t >= it->second) best = std::max<uint64_t>(best, t - it->second);
    }
    closedir(d);
    if (wall && !s.thread_ticks.empty()) {
        const double secs = double(best) / double(sysconf(_SC_CLK_TCK));
        s.hot_pct = cap(int(secs / (double(wall) / 1e9) * 100.0 + 0.5), 99);
    }
    s.thread_ticks.swap(now_ticks);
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
    sample_threads(s, wall);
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

// Glyph ids in the overlay font (nvn_present.cpp, kFont); 0 is blank.
inline uint32_t glyph_of(char ch) {
    if (ch >= '0' && ch <= '9') return uint32_t(15 + (ch - '0'));
    switch (ch) {
        case 'A': return 1;
        case 'R': return 6;
        case 'G': return 25;
        case 'C': return 26;
        case 'V': return 27;
        case 'M': return 28;
        case 'F': return 29;
        case 'P': return 30;
        case 'S': return 31;
        case 'U': return 32;
        case '%': return 33;
        case '.': return 34;
        default: return 0;
    }
}

inline std::string num(int v) {
    char b[16];
    std::snprintf(b, sizeof b, "%d", v);
    return b;
}

// Tint of a line (the overlay's alpha field, in quarters): 0 white, 1 green, 2 yellow, 3 red.
inline int tint_load(int pct) { return pct < 60 ? 1 : pct < 85 ? 2 : 3; }

struct Line {
    std::string text;
    int tint = 0;
};

// Over the last second: shown = frames that reached the screen (this is called once per drawn overlay), rendered =
// frames the game finished (g_rendered, counted in gpu_present even when the present is skipped), and the frame time of
// the rendered ones.
inline void fps_tick(int& shown, int& rendered, int& ms10) {
    static uint64_t t0 = now_ns(), shown_frames = 0, rendered0 = g_rendered.load(std::memory_order_relaxed);
    static int last_shown = 0, last_rendered = 0, last_ms10 = 0;
    const uint64_t now = now_ns();
    shown_frames++;
    if (now - t0 >= 1000000000ull) {
        const double dt = double(now - t0) / 1e9;
        const uint64_t r = g_rendered.load(std::memory_order_relaxed);
        last_shown = int(double(shown_frames) / dt + 0.5);
        last_rendered = int(double(r - rendered0) / dt + 0.5);
        last_ms10 = r > rendered0 ? int(dt * 1e4 / double(r - rendered0) + 0.5) : 0;
        shown_frames = 0, rendered0 = r, t0 = now;
    }
    shown = last_shown, rendered = last_rendered, ms10 = last_ms10;
}

// The stats block, top left, as text on a dark strip: one shape per three glyphs (overlay.frag, stats_text). Cells are
// whole pixels so the 5x7 glyphs stay sharp. Nothing is drawn unless NX_SHOW_FPS=1; the other NX_STAT_* switches pick
// the lines, NX_STAT_SIZE the cell size.
inline size_t emit_overlay(nx::plat::OverlayShape* shapes, size_t count, size_t max, float tw, float th, VkDevice d) {
    State& s = st();
    auto flag = [](const char* k) {
        std::string e = nx::plat::live_env(k);
        return !e.empty() && e[0] == '1';
    };
    const bool fps_on = flag("NX_SHOW_FPS") || flag("NX_STAT_ALL");
    const bool all = fps_on && flag("NX_STAT_ALL");
    const bool show_rendered = fps_on && (all || flag("NX_STAT_RENDERED"));
    const bool show_shown = fps_on && (all || flag("NX_STAT_SHOWN"));
    const bool gpu = fps_on && (all || flag("NX_STAT_GPU"));
    const bool show_vram = fps_on && (all || flag("NX_STAT_VRAM"));
    const bool ram = fps_on && (all || flag("NX_STAT_RAM"));
    const bool app = fps_on && (all || flag("NX_STAT_APP"));
    const bool frame_time = fps_on && (all || flag("NX_STAT_FRAMETIME"));
    const bool vram = show_vram || app;
    std::string mode = fps_on ? nx::plat::live_env("NX_STAT_CPU") : std::string();
    if (all && mode != "sep" && mode != "little" && mode != "big" && mode != "prime") mode = "avg";
    const bool cpu = mode == "avg" || mode == "sep" || mode == "little" || mode == "big" || mode == "prime";
    s.gpu_on.store(gpu, std::memory_order_relaxed);
    if (!fps_on) return count;
    if (gpu) gpu_poll(d);
    sample(gpu, vram, ram, app, cpu);
    const int n = s.cores ? s.cores : kMaxCores;

    int shown = 0, rendered = 0, ms10 = 0;
    fps_tick(shown, rendered, ms10);
    auto fps_tint = [](int v) { return v >= 50 ? 1 : v >= 30 ? 2 : 3; };
    // Rows: a label on the left, the value right-aligned, every row the same width so the panel is one block.
    constexpr size_t kLabelW = 9, kValueW = 15, kGroups = (kLabelW + kValueW) / 3;
    struct Row { std::string label, value; int label_tint, value_tint; };
    std::vector<Row> rows;
    if (show_rendered) rows.push_back({"FPS R", num(std::min(rendered, 999)), 0, fps_tint(rendered)});
    if (show_shown) rows.push_back({"FPS S", num(std::min(shown, 999)), 0, fps_tint(shown)});
    if (frame_time)
        rows.push_back({"MS", num(std::min(ms10, 9999) / 10) + "." + num(std::min(ms10, 9999) % 10), 0, fps_tint(rendered)});
    if (gpu) rows.push_back({"GPU", num(s.gpu_pct) + "%", 0, tint_load(s.gpu_pct)});
    if (cpu) {
        int lo = 0, hi = n - 1;
        bool avg = mode == "avg";
        if (mode == "little") lo = 0, hi = std::min(3, n - 1);
        else if (mode == "big") lo = 4, hi = std::min(6, n - 1);
        else if (mode == "prime") lo = hi = n - 1;
        if (lo > hi) avg = true;
        if (avg) {
            rows.push_back({"CPU", num(s.avg_pct) + "% M " + num(s.hot_pct) + "%", 0,
                            tint_load(std::max(s.avg_pct, s.hot_pct))});
        } else {
            std::string v;
            int worst = 0;
            for (int i = lo; i <= hi; i++) v += (v.empty() ? "" : " ") + num(s.core_pct[i]), worst = std::max(worst, s.core_pct[i]);
            rows.push_back({"CPU", v, 0, tint_load(worst)});
        }
    }
    if (ram) rows.push_back({"RAM", num(s.ram_pct) + "%", 0, s.ram_pct < 75 ? 1 : s.ram_pct < 90 ? 2 : 3});
    if (app) rows.push_back({"APP", num(s.app_mb) + "M", 0, 0});
    if ((app || show_vram) && s.vram_mb >= 0) rows.push_back({"VRAM", num(s.vram_mb) + "M", 0, 0});

    if (const char* stat_file = std::getenv("NX_STAT_FILE")) {
        static std::chrono::steady_clock::time_point last;
        const auto now = std::chrono::steady_clock::now();
        if (now - last > std::chrono::milliseconds(400)) {
            last = now;
            const std::string tmp = std::string(stat_file) + ".tmp";
            if (FILE* f = std::fopen(tmp.c_str(), "w")) {
                for (const Row& row : rows) std::fprintf(f, "%s\t%s\t%d\n", row.label.c_str(), row.value.c_str(), row.value_tint);
                std::fclose(f);
                std::rename(tmp.c_str(), stat_file);
            }
        }
    }

    const std::string size = nx::plat::live_env("NX_STAT_SIZE");
    const float per_height = size == "s" ? 0.0028f : size == "l" ? 0.0048f : 0.0036f;
    const float cell = std::max(2.0f, std::floor(th * per_height + 0.5f));
    const float r = cell * 10.0f / th;
    const float left = std::floor(0.175f * tw), top = std::floor(0.04f * th);
    for (size_t li = 0; li < rows.size(); li++) {
        std::string label = rows[li].label.substr(0, kLabelW);
        label.resize(kLabelW, ' ');
        std::string value = rows[li].value.size() > kValueW ? rows[li].value.substr(rows[li].value.size() - kValueW) : rows[li].value;
        value.insert(0, kValueW - value.size(), ' ');
        const std::string text = label + value;
        for (size_t g = 0; g < kGroups && count < max; g++) {
            uint32_t glyphs = 0;
            for (size_t k = 0; k < 3; k++) glyphs |= glyph_of(text[g * 3 + k]) << (6 * k);
            const int tint = g * 3 < kLabelW ? rows[li].label_tint : rows[li].value_tint;
            const float x = (left + (9.0f + 18.0f * float(g)) * cell) / tw;
            const float y = (top + (4.5f + 9.0f * float(li)) * cell) / th;
            shapes[count++] = {x, y, r, 0.25f * float(tint), 4096u + glyphs};
        }
    }
    return count;
}

}  // namespace nx::nvn::hud
