// The import on the phone (libnierimport.so, loaded by ImportActivity in its own process ":import"): the player's base
// game (XCI or NSP) and update 1.0.3 (NSP) with their keys -> the data folder the NCE build reads, then the shaders:
//   1. nxi::run_import: <data>/extract/romfs (the RomFS with the update applied) and <data>/exefs/{main,sdk}, checked
//      to be update 1.0.3 (main's build ID)
//   2. the shaders out of extract/romfs/data000.cpk (nier_shaders.cpp)
//   3. translated to SPIR-V (libspirvharness.so: NieR's shader translator built with NativeAOT) into <data>/spirv
//   Importer.run(baseFd, baseName, updateFd, updateName, keysPath, titleKeysPath, dataDir, workDir, jobs) -> 0, or an
//   error (Importer.error())
//   Importer.progress() -> {phase, done, total}: 1 importing (MiB), 2 extracting, 3 translating, 4 finishing, 5 done
#include <dirent.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <jni.h>
#include <android/log.h>
#include <sys/stat.h>
#include <unistd.h>

#include <atomic>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <iomanip>
#include <map>
#include <sstream>
#include <string>
#include <vector>

#include "nier_shaders.h"
#include "nximport.h"

namespace {

// NieR:Automata The End of YoRHa Edition (US) and the build ID of update 1.0.3's main (games/nier/game.cpp).
constexpr uint64_t kTitle = 0x010056B015FE8000ull;
constexpr const char* kBuild = "3C10EC35C5EF4C36";

std::atomic<int> g_phase{0}, g_done{0}, g_total{0};
std::atomic<bool> g_cancel{false};
std::mutex g_error_lock;
std::string g_error;

using HarnessMain = int (*)(int, const char**);
using HarnessProgress = void (*)(int*, int*);
HarnessProgress g_harness_progress = nullptr;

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

void remove_tree(const std::string& path) {
    if (DIR* d = opendir(path.c_str())) {
        while (dirent* e = readdir(d)) {
            std::string n = e->d_name;
            if (n == "." || n == "..") continue;
            std::string p = path + "/" + n;
            struct stat st{};
            if (lstat(p.c_str(), &st) == 0 && S_ISDIR(st.st_mode)) remove_tree(p);
            else unlink(p.c_str());
        }
        closedir(d);
    }
    rmdir(path.c_str());
}

int fail(const std::string& e) {
    set_error(e);
    g_phase = 0;
    return 1;
}

// main's build ID (NSO header +0x40, the first 8 bytes in hex), empty when it cannot be read.
std::string build_id(const std::string& main) {
    unsigned char id[8];
    int fd = open(main.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) return {};
    bool ok = pread(fd, id, 8, 0x40) == 8;
    close(fd);
    if (!ok) return {};
    char hex[17];
    for (int i = 0; i < 8; i++) std::snprintf(hex + 2 * i, 3, "%02X", id[i]);
    return hex;
}


// Detection-only NSO scan. A backward branch is a candidate, NOT proof of a safe spin loop.
// The full rewriter must additionally prove register/flag liveness and memory behavior.
void cpu_log(const std::string& message) {
    __android_log_print(ANDROID_LOG_INFO, "NieR-CPU", "%s", message.c_str());
}

uint32_t read_u32(const std::vector<uint8_t>& b, size_t at) {
    uint32_t v = 0;
    if (at + 4 <= b.size()) std::memcpy(&v, b.data() + at, 4);
    return v;
}

int64_t sign_extend(uint32_t value, unsigned bits) {
    const uint32_t sign = 1u << (bits - 1);
    return int64_t((value ^ sign) - sign);
}

bool decompress_nso_lz4(const uint8_t* in, size_t in_size,
                        uint8_t* out, size_t out_size) {
    size_t ip = 0, op = 0;
    while (ip < in_size) {
        const uint8_t token = in[ip++];
        size_t literals = token >> 4;
        if (literals == 15) {
            uint8_t b;
            do {
                if (ip >= in_size) return false;
                b = in[ip++];
                literals += b;
            } while (b == 255);
        }
        if (ip + literals > in_size || op + literals > out_size) return false;
        std::memcpy(out + op, in + ip, literals);
        ip += literals;
        op += literals;
        if (ip == in_size) break;
        if (ip + 2 > in_size) return false;

        const size_t offset = size_t(in[ip]) | (size_t(in[ip + 1]) << 8);
        ip += 2;
        if (!offset || offset > op) return false;

        size_t length = token & 15;
        if (length == 15) {
            uint8_t b;
            do {
                if (ip >= in_size) return false;
                b = in[ip++];
                length += b;
            } while (b == 255);
        }
        length += 4;
        if (op + length > out_size) return false;
        for (size_t i = 0; i < length; ++i, ++op)
            out[op] = out[op - offset];
    }
    return op == out_size;
}

bool load_nso_text(const std::string& path, std::vector<uint8_t>& text,
                   std::string& build_id, std::string& error) {
    int fd = open(path.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) { error = "cannot open " + path; return false; }

    struct stat st{};
    if (fstat(fd, &st) != 0 || st.st_size < 0x100 ||
        uint64_t(st.st_size) > (uint64_t(1) << 31)) {
        close(fd);
        error = "invalid NSO size: " + path;
        return false;
    }

    std::vector<uint8_t> raw(size_t(st.st_size));
    size_t got = 0;
    while (got < raw.size()) {
        ssize_t n = pread(fd, raw.data() + got, raw.size() - got, off_t(got));
        if (n <= 0) { close(fd); error = "short read: " + path; return false; }
        got += size_t(n);
    }
    close(fd);

    if (std::memcmp(raw.data(), "NSO0", 4) != 0) {
        error = "not an NSO file: " + path;
        return false;
    }

    uint32_t flags = read_u32(raw, 0x0C);
    uint32_t file_off = read_u32(raw, 0x10);
    uint32_t text_size = read_u32(raw, 0x18);
    uint32_t compressed_size = read_u32(raw, 0x60);

    if (!text_size || text_size > (512u << 20) ||
        uint64_t(file_off) + compressed_size > raw.size()) {
        error = "invalid text segment bounds: " + path;
        return false;
    }

    text.assign(text_size, 0);
    if (flags & 1u) {
        if (!decompress_nso_lz4(raw.data() + file_off, compressed_size,
                                text.data(), text.size())) {
            error = "text LZ4 decompression failed: " + path;
            return false;
        }
    } else {
        if (compressed_size < text_size) {
            error = "uncompressed text segment is truncated: " + path;
            return false;
        }
        std::memcpy(text.data(), raw.data() + file_off, text_size);
    }

    std::ostringstream id;
    id << std::hex << std::setfill('0');
    for (size_t i = 0; i < 32; ++i)
        id << std::setw(2) << unsigned(raw[0x40 + i]);
    build_id = id.str();
    return true;
}

std::string scan_spin_module(const std::string& name, const std::string& path) {
    cpu_log("spin-scan: begin module=" + name + " path=" + path);

    std::vector<uint8_t> text;
    std::string build, error;
    if (!load_nso_text(path, text, build, error)) {
        cpu_log("spin-scan: module=" + name + " skipped: " + error);
        return name + ": skipped: " + error + "\n";
    }

    std::map<uint32_t, std::vector<uint32_t>> heads;
    uint64_t branches = 0;
    for (uint32_t pc = 0; uint64_t(pc) + 4 <= text.size(); pc += 4) {
        const uint32_t w = read_u32(text, pc);
        int64_t delta = 0;
        bool branch = false;

        // B immediate (BL is deliberately excluded).
        if ((w & 0xFC000000u) == 0x14000000u) {
            delta = sign_extend(w & 0x03FFFFFFu, 26) * 4;
            branch = true;
        }
        // B.cond.
        else if ((w & 0xFF000010u) == 0x54000000u) {
            delta = sign_extend((w >> 5) & 0x7FFFFu, 19) * 4;
            branch = true;
        }
        // CBZ / CBNZ.
        else if ((w & 0x7E000000u) == 0x34000000u) {
            delta = sign_extend((w >> 5) & 0x7FFFFu, 19) * 4;
            branch = true;
        }
        // TBZ / TBNZ.
        else if ((w & 0x7E000000u) == 0x36000000u) {
            delta = sign_extend((w >> 5) & 0x3FFFu, 14) * 4;
            branch = true;
        }

        // Include backward control-flow edges up to 1 MiB.
        if (!branch || delta >= 0 || delta < -(1ll << 20)) continue;
        const int64_t target = int64_t(pc) + delta;
        if (target < 0 || (target & 3)) continue;
        heads[uint32_t(target)].push_back(pc);
        ++branches;
    }

    std::ostringstream out;
    out << name << ": build=" << build
        << " text_bytes=" << text.size()
        << " backward_candidates=" << branches
        << " candidate_heads=" << heads.size() << "\n";

    cpu_log("spin-scan: module=" + name + " build=" + build +
            " text_bytes=" + std::to_string(text.size()) +
            " candidate_branches=" + std::to_string(branches) +
            " candidate_heads=" + std::to_string(heads.size()));

    size_t shown = 0;
    for (const auto& entry : heads) {
        if (shown++ >= 64) break;
        std::ostringstream line;
        line << name << " head=0x" << std::hex << entry.first
             << " back_edges=" << std::dec << entry.second.size();
        out << line.str() << "\n";
        cpu_log("spin-scan: " + line.str());
    }
    if (heads.size() > 64)
        out << "... " << (heads.size() - 64) << " additional candidate heads omitted\n";

    return out.str();
}

std::string scan_spin_loops(const std::string& data_dir) {
    cpu_log("spin-scan: starting; originals will remain untouched");
    const std::string main_path = data_dir + "/exefs/main";
    const std::string sdk_path = data_dir + "/exefs/sdk";

    std::string report = "CPU spin-loop scan (candidate detection only)\n"
                         "No game code was modified.\n\n";
    report += scan_spin_module("main", main_path);
    report += "\n";
    report += scan_spin_module("sdk", sdk_path);

    const std::string output = data_dir + "/cpu-spin-scan.txt";
    FILE* f = std::fopen(output.c_str(), "wb");
    if (!f) {
        cpu_log("spin-scan: ERROR cannot write report " + output);
        return "ERROR: cannot write " + output + "\n\n" + report;
    }
    const size_t written = std::fwrite(report.data(), 1, report.size(), f);
    const int close_rc = std::fclose(f);
    if (written != report.size() || close_rc != 0) {
        cpu_log("spin-scan: ERROR writing report");
        return "ERROR: failed to write scan report\n\n" + report;
    }

    cpu_log("spin-scan: complete; report=" + output);
    return report + "\nSaved: " + output;
}

// Steps 2-4: the shaders out of <data>/extract/romfs/data000.cpk, translated to SPIR-V into <data>/spirv.
int shaders_step(const std::string& data_dir, const std::string& work_dir, int jobs, const std::string& base_name,
                 const std::string& update_name, const std::string& id) {
    std::string err;
    int rc = 0;
    // 2. the shaders out of the game
    g_phase = 2, g_done = 0, g_total = 0;
    remove_tree(work_dir);
    mkdir(work_dir.c_str(), 0700);
    const std::string extracted = work_dir + "/shaders";
    long blocks = nier::extract_shaders(data_dir + "/extract/romfs/data000.cpk", extracted,
                                        [](int d, int t) { g_done = d, g_total = t; }, err);
    if (blocks < 0) return fail(err);
    // 3. translated (the harness counts its own progress)
    g_phase = 3, g_done = 0, g_total = int(blocks);
    void* lib = dlopen("libspirvharness.so", RTLD_NOW);
    if (!lib) return fail(std::string("the shader translator is missing: ") + dlerror());
    auto harness = reinterpret_cast<HarnessMain>(dlsym(lib, "spirv_harness_main"));
    g_harness_progress = reinterpret_cast<HarnessProgress>(dlsym(lib, "spirv_harness_progress"));
    if (!harness || !g_harness_progress) return fail("the shader translator is incomplete");
    const std::string out_new = data_dir + "/spirv.new";
    remove_tree(out_new);
    std::string jobs_s = std::to_string(jobs > 0 ? jobs : 4);
    const char* args[] = {"--batch", extracted.c_str(), "--out", out_new.c_str(), "--jobs", jobs_s.c_str(), "--no-val"};
    rc = harness(int(sizeof args / sizeof args[0]), args);
    if (rc != 0) return fail("the shader translation failed (code " + std::to_string(rc) + ")");
    // 4. in place of the old set; a note of what it was made from
    g_phase = 4;
    const std::string out = data_dir + "/spirv", old = data_dir + "/spirv.old";
    remove_tree(old);
    rename(out.c_str(), old.c_str());
    if (rename(out_new.c_str(), out.c_str()) != 0) return fail("cannot write " + out);
    remove_tree(old);
    remove_tree(work_dir);
    if (FILE* f = std::fopen((out + "/import.txt").c_str(), "w")) {
        std::fprintf(f, "%s\n%s\n%s\n%ld shaders\n", base_name.c_str(), update_name.c_str(), id.c_str(), blocks);
        std::fclose(f);
    }
    g_phase = 5;
    return 0;
}

// Rebuild shaders: steps 2-4 again on the data already on the phone (no base game, update or keys), then the pipeline
// caches (pipelines_*) are removed because they were made from the old shaders.
int retranslate(const std::string& data_dir, const std::string& work_dir, int jobs) {
    g_phase = 2, g_done = 0, g_total = 0, g_cancel = false;
    set_error("");
    const std::string id = build_id(data_dir + "/exefs/main");
    if (id.empty()) return fail("the prepared data has no exefs/main: prepare the game first");
    std::string base = "(rebuilt)", update = "(rebuilt)";
    if (FILE* f = std::fopen((data_dir + "/spirv/import.txt").c_str(), "r")) {
        char b[512];
        auto line = [&](std::string& to) {
            if (!std::fgets(b, sizeof b, f)) return;
            to = b;
            while (!to.empty() && (to.back() == '\n' || to.back() == '\r')) to.pop_back();
        };
        line(base);
        line(update);
        std::fclose(f);
    }
    int rc = shaders_step(data_dir, work_dir, jobs, base, update, id);
    if (rc != 0) return rc;
    if (DIR* d = opendir(data_dir.c_str())) {
        while (dirent* e = readdir(d)) {
            if (std::strncmp(e->d_name, "pipelines_", 10) == 0) unlink((data_dir + "/" + e->d_name).c_str());
        }
        closedir(d);
    }
    return 0;
}

int run(int base_fd, const std::string& base_name, int update_fd, const std::string& update_name, const std::string& keys,
        const std::string& title_keys, const std::string& data_dir, const std::string& work_dir, int jobs) {
    g_phase = 1, g_done = 0, g_total = 0, g_cancel = false;
    set_error("");
    // 1. the game with its update, written where the NCE build reads it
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
    opt.title_id = 0;  // accept any regional base/update pair (010056B015FE8000 US/EU/JP, 0100B8E016F76000 Asia)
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
    if (rc != 0) return fail(err);
    std::string id = build_id(data_dir + "/exefs/main");
    if (id.empty()) return fail("the import wrote no exefs/main");
    return shaders_step(data_dir, work_dir, jobs, base_name, update_name, id);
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

JNIEXPORT jint JNICALL Java_io_github_nierrecomp_Importer_retranslate(JNIEnv* env, jclass, jstring data_dir,
                                                                      jstring work_dir, jint jobs) {
    return retranslate(jstr(env, data_dir), jstr(env, work_dir), jobs);
}

JNIEXPORT jstring JNICALL Java_io_github_nierrecomp_Importer_scanSpinLoops(JNIEnv* env, jclass,
                                                                                   jstring data_dir) {
    const std::string result = scan_spin_loops(jstr(env, data_dir));
    return env->NewStringUTF(result.c_str());
}

JNIEXPORT jintArray JNICALL Java_io_github_nierrecomp_Importer_progress(JNIEnv* env, jclass) {
    int v[3] = {g_phase.load(), g_done.load(), g_total.load()};
    if (v[0] == 3 && g_harness_progress) g_harness_progress(&v[1], &v[2]);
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
