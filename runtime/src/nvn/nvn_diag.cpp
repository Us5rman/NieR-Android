#include <algorithm>
#include <cstdio>
#include <map>
#include <mutex>
#include <string>
#include <vector>

#include "nvn_draw_state.h"
#include "nvn_pipeline.h"
#include "platform.h"

namespace nx::nvn {

namespace {

std::mutex g_mu;

struct UploadStat {
    uint64_t bytes = 0, count = 0, again = 0, partial = 0;
    uint32_t w = 0, h = 0, format = 0, levels = 0, stride = 0, vk_format = 0;
    uint64_t memory = 0, size = 0;
};
std::map<uint64_t, UploadStat> g_uploads;
uint64_t g_upload_bytes = 0, g_upload_count = 0;

struct NoImageStat {
    uint64_t draws = 0;
    uint32_t w = 0, h = 0, levels = 0;
    std::map<uint64_t, uint64_t> textures;
};
std::map<uint32_t, NoImageStat> g_no_image;

struct ShadowDrawStat {
    uint64_t draws = 0;
    std::string text;
};
std::map<std::string, ShadowDrawStat> g_shadow_draws;

struct DepthSampleStat {
    uint64_t samples = 0;
    std::string text;
};
std::map<std::string, DepthSampleStat> g_depth_samples;

const char* format_name(uint32_t f) {
    switch (f) {
        case 0x41: return "BC1";
        case 0x42: return "BC1A";
        case 0x43: return "BC2";
        case 0x44: return "BC3";
        case 0x45: return "BC1-srgb";
        case 0x46: return "BC1A-srgb";
        case 0x47: return "BC2-srgb";
        case 0x48: return "BC3-srgb";
        case 0x49: return "BC4";
        case 0x4a: return "BC4-snorm";
        case 0x4b: return "BC5";
        case 0x4c: return "BC5-snorm";
        case 0x4d: return "BC7";
        case 0x4e: return "BC7-srgb";
        case 0x4f: return "BC6H-s";
        case 0x50: return "BC6H-u";
        case 0x3f: return "R11G11B10F";
        case 0x25: return "RGBA8";
        case 0xfa: return "shadow-colour";
        default: return "";
    }
}

bool diag_on() { return plat::kDiagnostics; }

}  // namespace

void diag_texture_upload(const Texture& t, const GpuImage& img, uint64_t bytes, bool again, uint64_t lo, uint64_t hi) {
    if (!diag_on()) return;
    std::lock_guard<std::mutex> lock(g_mu);
    g_upload_bytes += bytes, g_upload_count++;
    UploadStat& s = g_uploads[t.memory ^ (uint64_t(t.format) << 56) ^ (uint64_t(t.width) << 20) ^ t.height];
    s.bytes += bytes, s.count++;
    if (again) s.again++;
    if (hi != UINT64_MAX) s.partial++;
    s.w = t.width, s.h = t.height, s.format = t.format, s.levels = t.levels, s.stride = t.stride;
    s.vk_format = uint32_t(img.format), s.memory = t.memory, s.size = t.storage_size;
}

void diag_no_image(uint64_t texture) {
    if (!diag_on()) return;
    const Texture* t = get<Texture>(texture);
    if (!t) return;
    std::lock_guard<std::mutex> lock(g_mu);
    NoImageStat& s = g_no_image[t->format];
    s.draws++;
    s.w = std::max(s.w, t->width), s.h = std::max(s.h, t->height), s.levels = t->levels;
    s.textures[t->memory]++;
}

void diag_shadow_sampler(const SamplerInfo& s, bool compare, uint32_t vk_op) {
    if (!diag_on()) return;
    log("diag shadow sampler: game compare mode %u func %u, filter %u/%u, wrap %u %u %u -> Vulkan compare %s op %u",
        s.compare_mode, s.compare_func, s.min_filter, s.mag_filter, s.wrap[0], s.wrap[1], s.wrap[2],
        compare ? "on" : "off", vk_op);
}

void diag_shadow_draw(const Targets& t) {
    if (!diag_on() || !t.depth) return;
    const GpuImage* d = image_of(t.depth);
    if (!d) return;
    uint32_t colours = 0;
    for (uint32_t k = 0; k < t.color_count; k++) colours += t.colors[k] != 0;
    const replay::State& s = replay::g_state;
    char key[320];
    std::snprintf(key, sizeof key,
                  "%ux%u vkfmt %d colours %u: depth test %u write %u func %u range %g..%g bias %g/%g/%g clamp %d "
                  "cull %u offsets %u viewport %d,%d %dx%d",
                  d->width, d->height, int(d->format), colours, s.depth.depth_test, s.depth.depth_write,
                  s.depth.depth_func, double(s.depth_near), double(s.depth_far), double(s.bias_factor),
                  double(s.bias_units), double(s.bias_clamp), int(s.depth_clamp), s.polygon.cull,
                  s.polygon.offset_enables, s.viewport[0], s.viewport[1], s.viewport[2], s.viewport[3]);
    std::lock_guard<std::mutex> lock(g_mu);
    ShadowDrawStat& st = g_shadow_draws[key];
    if (!st.draws++) {
        st.text = key;
        log("diag shadow pass (new state): %s, depth rendered %d, layout %d", key, int(d->rendered), int(d->layout));
    }
}

void diag_depth_sample(const Texture& t, const GpuImage& img) {
    if (!diag_on()) return;
    char key[200];
    std::snprintf(key, sizeof key, "%ux%u vkfmt %d nvn %#x: rendered %d uploaded %d layout %d", img.width, img.height,
                  int(img.format), t.format, int(img.rendered), int(img.uploaded), int(img.layout));
    std::lock_guard<std::mutex> lock(g_mu);
    DepthSampleStat& s = g_depth_samples[key];
    if (!s.samples++) {
        s.text = key;
        log("diag depth texture sampled (new): %s, rendered at pass %llu", key, (unsigned long long)img.rendered_at);
    }
}

void diag_log(uint64_t frames) {
    if (!diag_on() || !frames) return;
    std::lock_guard<std::mutex> lock(g_mu);
    if (g_upload_count) {
        std::vector<const UploadStat*> top;
        for (const auto& kv : g_uploads) top.push_back(&kv.second);
        std::sort(top.begin(), top.end(), [](const UploadStat* a, const UploadStat* b) { return a->bytes > b->bytes; });
        log("diag uploads: textures %.2f MB per frame in %llu uploads over %llu frames (%zu distinct textures); the rest "
            "of the per-frame upload is buffers (see the dedup log)",
            double(g_upload_bytes) / 1e6 / double(frames), (unsigned long long)g_upload_count,
            (unsigned long long)frames, g_uploads.size());
        for (size_t k = 0; k < top.size() && k < 12; k++) {
            const UploadStat& s = *top[k];
            log("diag upload #%zu: %.1f MB total, %llu times (%llu re-uploads, %llu partial), %ux%u %u levels fmt %#x %s "
                "stride %u vk %u, memory %llx size %llu KB, %.2f MB each",
                k + 1, double(s.bytes) / 1e6, (unsigned long long)s.count, (unsigned long long)s.again,
                (unsigned long long)s.partial, s.w, s.h, s.levels, s.format, format_name(s.format), s.stride,
                s.vk_format, (unsigned long long)s.memory, (unsigned long long)(s.size >> 10),
                double(s.bytes) / 1e6 / double(std::max<uint64_t>(1, s.count)));
        }
    }
    g_uploads.clear(), g_upload_bytes = g_upload_count = 0;
    for (const auto& kv : g_no_image)
        log("diag no image: format %#x %s, %llu draws sampled the dummy, %zu distinct textures, largest %ux%u, %u levels",
            kv.first, format_name(kv.first), (unsigned long long)kv.second.draws, kv.second.textures.size(),
            kv.second.w, kv.second.h, kv.second.levels);
    g_no_image.clear();
    for (const auto& kv : g_shadow_draws)
        log("diag shadow pass draws: %llu x %s", (unsigned long long)kv.second.draws, kv.second.text.c_str());
    g_shadow_draws.clear();
    for (const auto& kv : g_depth_samples)
        log("diag depth texture samples: %llu x %s", (unsigned long long)kv.second.samples, kv.second.text.c_str());
    g_depth_samples.clear();
}

}  // namespace nx::nvn
