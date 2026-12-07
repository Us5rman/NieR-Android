#include "live_settings.h"
#include "platform.h"

#include <atomic>
#include <cstdlib>
#include <cstring>
#include <map>
#include <mutex>

#if defined(__ANDROID__)
#include <jni.h>
#endif

namespace nx::plat {

namespace {

std::mutex g_mu;
std::map<std::string, std::string> g_values;
std::atomic<uint32_t> g_version{1};

}  // namespace

std::string live_env(const char* name, const char* fallback) {
    {
        std::lock_guard<std::mutex> lock(g_mu);
        auto it = g_values.find(name);
        if (it != g_values.end()) return it->second;
    }
    const char* e = std::getenv(name);
    return e ? e : fallback;
}

void live_set(const char* name, const char* value) {
    {
        std::lock_guard<std::mutex> lock(g_mu);
        g_values[name] = value ? value : "";
    }
    g_version.fetch_add(1, std::memory_order_release);
}

uint32_t live_version() { return g_version.load(std::memory_order_acquire); }

}  // namespace nx::plat

#if defined(__ANDROID__)
extern "C" JNIEXPORT void JNICALL Java_io_github_nierrecomp_GameActivity_nativeSetting(JNIEnv* env, jclass, jstring key,
                                                                                         jstring value) {
    if (!key || !value) return;
    const char* k = env->GetStringUTFChars(key, nullptr);
    const char* v = env->GetStringUTFChars(value, nullptr);
    if (k && v && std::strcmp(k, "NX_LOG") == 0)
        nx::log("lifecycle: %s", v);
    else if (k && v)
        nx::plat::live_set(k, v);
    if (k) env->ReleaseStringUTFChars(key, k);
    if (v) env->ReleaseStringUTFChars(value, v);
}
#endif
