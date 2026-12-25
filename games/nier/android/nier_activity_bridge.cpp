// JNI bridge for the retained NieR Android app and the vendored Peanuts Native host.
#include <android/log.h>
#include <android/native_window_jni.h>
#include <jni.h>

#include <atomic>
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <cstdlib>
#include <fcntl.h>
#include <pthread.h>
#include <string>
#include <unistd.h>
#include <vector>

extern "C" {
#include "input_android.h"
#include "vk_android.h"
}

extern "C" int nxhost_main(int argc, char** argv);

namespace {
constexpr char kTag[] = "nier";
std::atomic<bool> g_host_started{false};

std::string copy_string(JNIEnv* env, jstring value) {
    if (!value) return {};
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (!chars) return {};
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}

std::vector<std::string> copy_strings(JNIEnv* env, jobjectArray array) {
    std::vector<std::string> result;
    if (!array) return result;
    const jsize count = env->GetArrayLength(array);
    result.reserve(static_cast<size_t>(count));
    for (jsize i = 0; i < count; ++i) {
        auto value = static_cast<jstring>(env->GetObjectArrayElement(array, i));
        result.push_back(copy_string(env, value));
        if (value) env->DeleteLocalRef(value);
    }
    return result;
}

struct StartRequest {
    std::vector<std::string> args;
    std::vector<std::string> env;
    std::string log_path;
    std::string cwd;
};

void* host_thread(void* opaque) {
    StartRequest request = std::move(*static_cast<StartRequest*>(opaque));
    delete static_cast<StartRequest*>(opaque);
    for (const std::string& pair : request.env) {
        const size_t eq = pair.find('=');
        if (eq != std::string::npos && eq != 0)
            setenv(pair.substr(0, eq).c_str(), pair.substr(eq + 1).c_str(), 1);
    }
    nxhost_input_env_changed();
    if (!request.cwd.empty() && chdir(request.cwd.c_str()) != 0)
        __android_log_print(ANDROID_LOG_WARN, kTag, "nativeStart: chdir(%s): %s", request.cwd.c_str(), strerror(errno));
    if (!request.log_path.empty()) {
        const int fd = open(request.log_path.c_str(), O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
        if (fd >= 0) {
            dup2(fd, STDOUT_FILENO);
            dup2(fd, STDERR_FILENO);
            close(fd);
        } else {
            __android_log_print(ANDROID_LOG_WARN, kTag, "nativeStart: open(%s): %s", request.log_path.c_str(), strerror(errno));
        }
    }
    std::vector<char*> argv;
    argv.reserve(request.args.size() + 1);
    for (std::string& arg : request.args) argv.push_back(arg.data());
    argv.push_back(nullptr);
    const int result = nxhost_main(static_cast<int>(request.args.size()), argv.data());
    __android_log_print(ANDROID_LOG_INFO, kTag, "Peanuts host returned %d", result);
    return nullptr;
}

const char* control_label(uint64_t buttons, int kind, int stick) {
    if (kind == NXT_STICK) return stick == 0 ? "LS" : "RS";
    switch (buttons) {
        case DM_BTN_A: return "A"; case DM_BTN_B: return "B"; case DM_BTN_X: return "X"; case DM_BTN_Y: return "Y";
        case DM_BTN_LS: return "L3"; case DM_BTN_RS: return "R3"; case DM_BTN_L: return "L"; case DM_BTN_R: return "R";
        case DM_BTN_ZL: return "ZL"; case DM_BTN_ZR: return "ZR"; case DM_BTN_PLUS: return "+"; case DM_BTN_MINUS: return "-";
        case DM_BTN_LEFT: return "<"; case DM_BTN_UP: return "^"; case DM_BTN_RIGHT: return ">"; case DM_BTN_DOWN: return "v";
        default: return kind == NXT_DPAD ? "D" : "";
    }
}
}  // namespace

extern "C" JNIEXPORT jint JNICALL
Java_io_github_nierrecomp_GameActivity_nativeStart(JNIEnv* env, jclass, jobjectArray args,
                                                    jobjectArray env_pairs, jstring log_path, jstring cwd) {
    if (g_host_started.exchange(true)) return -1;
    StartRequest* request = new StartRequest{
        copy_strings(env, args), copy_strings(env, env_pairs), copy_string(env, log_path), copy_string(env, cwd)};
    if (request->args.size() < 2) {
        delete request;
        g_host_started.store(false);
        return -2;
    }
    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setstacksize(&attr, 8u * 1024u * 1024u);
    pthread_t thread;
    const int result = pthread_create(&thread, &attr, host_thread, request);
    pthread_attr_destroy(&attr);
    if (result != 0) {
        delete request;
        g_host_started.store(false);
        return -result;
    }
    pthread_detach(thread);
    return 0;
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_nierrecomp_GameActivity_nativeSetSurface(JNIEnv* env, jclass, jobject surface) {
    ANativeWindow* window = surface ? ANativeWindow_fromSurface(env, surface) : nullptr;
    nxhost_set_window(window);
    if (window) ANativeWindow_release(window);
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_nierrecomp_GameActivity_nativeLifecycle(JNIEnv*, jclass, jint event) {
    nxhost_lifecycle(event);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_nierrecomp_GameActivity_nativeInputKey(JNIEnv*, jclass, jint device, jint key_code, jboolean down) {
    return nxhost_input_key(device, key_code, down == JNI_TRUE) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_nierrecomp_GameActivity_nativeInputAxes(JNIEnv* env, jclass, jint device,
                                                        jintArray axes, jfloatArray values) {
    if (!axes || !values) return JNI_FALSE;
    const jsize axis_count = env->GetArrayLength(axes);
    const jsize value_count = env->GetArrayLength(values);
    if (axis_count != value_count) return JNI_FALSE;
    std::vector<jint> axis_values(static_cast<size_t>(axis_count));
    std::vector<jfloat> float_values(static_cast<size_t>(value_count));
    if (axis_count) {
        env->GetIntArrayRegion(axes, 0, axis_count, axis_values.data());
        env->GetFloatArrayRegion(values, 0, value_count, float_values.data());
        if (env->ExceptionCheck()) return JNI_FALSE;
    }
    return nxhost_input_axes(device, axis_values.data(), float_values.data(), axis_count) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_nierrecomp_GameActivity_nativeInputTouch(JNIEnv*, jclass, jint action, jint id, jfloat x, jfloat y) {
    nxhost_input_touch(action, id, x, y);
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_io_github_nierrecomp_GameActivity_nativeTouchControls(JNIEnv* env, jclass) {
    nxhost_touch_control controls[NXT_MAX]{};
    const int count = nxhost_touch_controls(controls, NXT_MAX);
    if (count <= 0) return env->NewFloatArray(0);
    std::vector<jfloat> values(static_cast<size_t>(count) * 6);
    for (int i = 0; i < count; ++i) {
        const size_t o = static_cast<size_t>(i) * 6;
        values[o] = static_cast<jfloat>(controls[i].kind);
        values[o + 1] = static_cast<jfloat>(controls[i].buttons);
        values[o + 2] = static_cast<jfloat>(controls[i].stick);
        values[o + 3] = controls[i].x;
        values[o + 4] = controls[i].y;
        values[o + 5] = controls[i].r;
    }
    jfloatArray result = env->NewFloatArray(static_cast<jsize>(values.size()));
    if (result) env->SetFloatArrayRegion(result, 0, static_cast<jsize>(values.size()), values.data());
    return result;
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_io_github_nierrecomp_GameActivity_nativeTouchState(JNIEnv* env, jclass) {
    nxhost_touch_control controls[NXT_MAX]{};
    const int count = nxhost_touch_controls(controls, NXT_MAX);
    if (count <= 0) return env->NewFloatArray(0);
    uint64_t pressed[NXT_MAX]{};
    float sticks[4]{};
    nxhost_touch_controls_state(pressed, count, sticks);
    std::vector<jfloat> values(static_cast<size_t>(count) * 3);
    for (int i = 0; i < count; ++i) {
        values[static_cast<size_t>(i) * 3] = static_cast<jfloat>(pressed[i]);
        if (controls[i].kind == NXT_STICK && controls[i].stick >= 0 && controls[i].stick < 2) {
            values[static_cast<size_t>(i) * 3 + 1] = sticks[controls[i].stick * 2];
            values[static_cast<size_t>(i) * 3 + 2] = sticks[controls[i].stick * 2 + 1];
        }
    }
    jfloatArray result = env->NewFloatArray(static_cast<jsize>(values.size()));
    if (result) env->SetFloatArrayRegion(result, 0, static_cast<jsize>(values.size()), values.data());
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_nierrecomp_GameActivity_nativeSetTouchControls(JNIEnv* env, jclass, jfloatArray values) {
    if (!values) { nxhost_touch_controls_set(nullptr, 0); return; }
    const jsize length = env->GetArrayLength(values);
    if (length <= 0 || length % 6 != 0 || length / 6 > NXT_MAX) { nxhost_touch_controls_set(nullptr, 0); return; }
    std::vector<jfloat> input(static_cast<size_t>(length));
    env->GetFloatArrayRegion(values, 0, length, input.data());
    if (env->ExceptionCheck()) return;
    const int count = length / 6;
    nxhost_touch_control controls[NXT_MAX]{};
    for (int i = 0; i < count; ++i) {
        const size_t o = static_cast<size_t>(i) * 6;
        controls[i].kind = static_cast<int>(input[o]);
        controls[i].buttons = static_cast<uint64_t>(static_cast<uint32_t>(input[o + 1]));
        controls[i].stick = static_cast<int>(input[o + 2]);
        controls[i].x = input[o + 3];
        controls[i].y = input[o + 4];
        controls[i].r = input[o + 5];
        snprintf(controls[i].label, sizeof controls[i].label, "%s",
                 control_label(controls[i].buttons, controls[i].kind, controls[i].stick));
    }
    nxhost_touch_controls_set(controls, count);
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_nierrecomp_GameActivity_nativeTouchControlsEnable(JNIEnv*, jclass, jboolean enabled) {
    nxhost_touch_controls_enable(enabled == JNI_TRUE);
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_nierrecomp_GameActivity_nativeNote(JNIEnv* env, jclass, jstring text) {
    if (!text) return;
    const std::string note = copy_string(env, text);
    __android_log_print(ANDROID_LOG_INFO, kTag, "%s", note.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_nierrecomp_GameActivity_nativeSetting(JNIEnv* env, jclass, jstring key, jstring value) {
    const std::string name = copy_string(env, key);
    const std::string contents = copy_string(env, value);
    if (!name.empty()) setenv(name.c_str(), contents.c_str(), 1);
}
