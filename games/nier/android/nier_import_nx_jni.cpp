// Android importer bridge for the retained NieR Java Importer API. It reuses the existing
// android/wonder/importer parser, writes the ExeFS/RomFS inputs PeanutsPack expects, and leaves
// shader translation to the later Peanuts pack pipeline (no nier_shaders.cpp or SPIRV harness).
#include <android/log.h>
#include <jni.h>

#include <atomic>
#include <fcntl.h>
#include <mutex>
#include <string>
#include <vector>
#include <unistd.h>

#include "nximport.h"

namespace {
constexpr uint64_t kTitleId = 0x010056B015FE8000ull;
std::atomic<bool> g_cancel{false};
std::atomic<int> g_phase{0};
std::atomic<int> g_done{0};
std::atomic<int> g_total{0};
std::mutex g_error_mutex;
std::string g_error;

std::string java_string(JNIEnv* env, jstring value) {
    if (!value) return {};
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (!chars) return {};
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}

void set_error(std::string error) {
    std::lock_guard<std::mutex> lock(g_error_mutex);
    g_error = std::move(error);
}

int key_fd(const std::string& path, const char* label, std::string& error) {
    if (path.empty()) return -1;
    const int fd = open(path.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) error = std::string("cannot open ") + label + " key file: " + path;
    return fd;
}
}  // namespace

extern "C" JNIEXPORT jint JNICALL
Java_io_github_nierrecomp_Importer_run(JNIEnv* env, jclass, jint base_fd, jstring base_name,
                                       jint update_fd, jstring update_name, jstring keys_path,
                                       jstring title_keys_path, jstring data_dir, jstring work_dir, jint jobs) {
    (void)work_dir;
    (void)jobs;
    g_cancel.store(false);
    g_phase.store(1);
    g_done.store(0);
    g_total.store(0);
    set_error("");

    const std::string base = java_string(env, base_name);
    const std::string update = java_string(env, update_name);
    const std::string prod_keys = java_string(env, keys_path);
    const std::string title_keys = java_string(env, title_keys_path);
    const std::string output = java_string(env, data_dir);
    if (base.empty() || update.empty() || output.empty() || base_fd < 0 || update_fd < 0) {
        set_error("base, update, their readable file descriptors, and output directory are required");
        g_phase.store(0);
        return 1;
    }

    std::string error;
    const int prod_fd = key_fd(prod_keys, "production", error);
    if (prod_fd < 0) {
        set_error(error.empty() ? "production keys path is required" : error);
        g_phase.store(0);
        return 1;
    }
    const int title_fd = key_fd(title_keys, "title", error);
    if (!error.empty()) {
        close(prod_fd);
        set_error(error);
        g_phase.store(0);
        return 1;
    }

    nxi::Options options;
    options.out_dir = output;
    options.title_id = kTitleId;
    options.keep_exefs = true;
    options.cancel = &g_cancel;
    options.on_progress = [](const nxi::Progress& progress) {
        if (progress.phase == "done") {
            g_phase.store(5);
        } else {
            g_phase.store(1);
        }
        g_done.store(static_cast<int>(progress.done > 0x7fffffff ? 0x7fffffff : progress.done));
        g_total.store(static_cast<int>(progress.total > 0x7fffffff ? 0x7fffffff : progress.total));
    };
    options.on_log = [](const std::string& line) {
        __android_log_print(ANDROID_LOG_INFO, "nierimport", "%s", line.c_str());
    };
    std::vector<nxi::InputFile> inputs{{base, base_fd}, {update, update_fd}, {"prod.keys", prod_fd}};
    if (title_fd >= 0) inputs.push_back({"title.keys", title_fd});
    const int result = nxi::run_import(inputs, options, error);
    close(prod_fd);
    if (title_fd >= 0) close(title_fd);
    if (result != 0) {
        set_error(error.empty() ? "NieR game import failed" : error);
        g_phase.store(0);
        return result;
    }
    g_phase.store(5);
    return 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_nierrecomp_Importer_retranslate(JNIEnv* env, jclass, jstring, jstring, jint) {
    (void)env;
    set_error("shader translation is handled by PeanutsPack after import");
    return 1;
}

extern "C" JNIEXPORT jintArray JNICALL
Java_io_github_nierrecomp_Importer_progress(JNIEnv* env, jclass) {
    const jint values[] = {g_phase.load(), g_done.load(), g_total.load()};
    jintArray result = env->NewIntArray(3);
    if (result) env->SetIntArrayRegion(result, 0, 3, values);
    return result;
}

extern "C" JNIEXPORT jstring JNICALL
Java_io_github_nierrecomp_Importer_error(JNIEnv* env, jclass) {
    std::lock_guard<std::mutex> lock(g_error_mutex);
    return env->NewStringUTF(g_error.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_nierrecomp_Importer_cancel(JNIEnv*, jclass) {
    g_cancel.store(true);
}
