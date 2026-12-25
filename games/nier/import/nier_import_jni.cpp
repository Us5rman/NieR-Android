// The phone-side importer writes the player's selected base game and update into the data folder
// consumed by the NieR runtime. PeanutsPack prepares the runtime pack from the imported files in Java.
#include <fcntl.h>
#include <jni.h>
#include <sys/stat.h>
#include <unistd.h>

#include <atomic>
#include <mutex>
#include <string>
#include <vector>

#include "nximport.h"

namespace {

std::atomic<int> g_phase{0}, g_done{0}, g_total{0};
std::atomic<bool> g_cancel{false};
std::mutex g_error_lock;
std::string g_error;

void set_error(const std::string& e) {
    std::lock_guard lk(g_error_lock);
    g_error = e;
}

std::string jstr(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* c = env->GetStringUTFChars(s, nullptr);
    std::string out = c ? c : "";
    if (c) env->ReleaseStringUTFChars(s, c);
    return out;
}

int fail(const std::string& e) {
    set_error(e);
    g_phase = 0;
    return 1;
}

bool is_regular_file(const std::string& path) {
    struct stat st{};
    return stat(path.c_str(), &st) == 0 && S_ISREG(st.st_mode);
}

int run(int base_fd, const std::string& base_name, int update_fd, const std::string& update_name,
        const std::string& keys, const std::string& title_keys, const std::string& data_dir,
        const std::string& work_dir, int jobs) {
    (void)work_dir;
    (void)jobs;
    g_phase = 1;
    g_done = 0;
    g_total = 0;
    g_cancel = false;
    set_error("");

    std::vector<nxi::InputFile> in;
    in.push_back({base_name, base_fd});
    in.push_back({update_name, update_fd});
    int kfd = open(keys.c_str(), O_RDONLY | O_CLOEXEC);
    if (kfd < 0) return fail("cannot read prod.keys");
    in.push_back({"prod.keys", kfd});
    int tfd = title_keys.empty() ? -1 : open(title_keys.c_str(), O_RDONLY | O_CLOEXEC);
    if (tfd >= 0) in.push_back({"title.keys", tfd});

    nxi::Options opt;
    opt.out_dir = data_dir;
    opt.title_id = 0;  // accept supported regional base/update pairs
    opt.keep_exefs = true;
    opt.cancel = &g_cancel;
    opt.on_progress = [](const nxi::Progress& p) {
        g_done = int(p.done >> 20);
        g_total = int(p.total >> 20);
    };

    std::string err;
    int rc = nxi::run_import(in, opt, err);
    close(kfd);
    if (tfd >= 0) close(tfd);
    if (rc != 0) return fail(err.empty() ? "game import failed" : err);

    // PeanutsPack's synthetic dump requires both the executable and NPDM metadata.
    g_phase = 2;
    g_done = 0;
    g_total = 0;
    const std::string exefs = data_dir + "/exefs/";
    if (!is_regular_file(exefs + "main")) return fail("the import did not produce exefs/main");
    if (!is_regular_file(exefs + "main.npdm")) return fail("the import did not produce exefs/main.npdm, required by the Peanuts packer");

    g_phase = 3;
    return 0;
}

}  // namespace

extern "C" {

JNIEXPORT jint JNICALL Java_io_github_nierrecomp_Importer_run(JNIEnv* env, jclass, jint base_fd, jstring base_name,
                                                              jint update_fd, jstring update_name, jstring keys,
                                                              jstring title_keys, jstring data_dir, jstring work_dir,
                                                              jint jobs) {
    return run(base_fd, jstr(env, base_name), update_fd, jstr(env, update_name), jstr(env, keys), jstr(env, title_keys),
               jstr(env, data_dir), jstr(env, work_dir), jobs);
}

JNIEXPORT jintArray JNICALL Java_io_github_nierrecomp_Importer_progress(JNIEnv* env, jclass) {
    int v[3] = {g_phase.load(), g_done.load(), g_total.load()};
    jintArray a = env->NewIntArray(3);
    env->SetIntArrayRegion(a, 0, 3, v);
    return a;
}

JNIEXPORT jstring JNICALL Java_io_github_nierrecomp_Importer_error(JNIEnv* env, jclass) {
    std::lock_guard lk(g_error_lock);
    return env->NewStringUTF(g_error.c_str());
}

JNIEXPORT void JNICALL Java_io_github_nierrecomp_Importer_cancel(JNIEnv*, jclass) { g_cancel = true; }

}  // extern "C"
