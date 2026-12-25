// Compatibility JNI exports for the retained app package. The upstream dm_pack.c API and
// interpreter behavior stay unchanged; only its original dev.peanuts.app JNI class is bridged.
#include <jni.h>

#include <string>
#include <vector>

#include "dm_pack.h"

namespace {
std::string copy_string(JNIEnv* env, jstring value) {
    if (!value) return {};
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (!chars) return {};
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}

std::vector<std::string> copy_array(JNIEnv* env, jobjectArray values) {
    std::vector<std::string> result;
    if (!values) return result;
    const jsize count = env->GetArrayLength(values);
    result.reserve(static_cast<size_t>(count));
    for (jsize i = 0; i < count; ++i) {
        auto value = static_cast<jstring>(env->GetObjectArrayElement(values, i));
        result.push_back(copy_string(env, value));
        if (value) env->DeleteLocalRef(value);
    }
    return result;
}
}  // namespace

extern "C" JNIEXPORT jint JNICALL
Java_io_github_nierrecomp_PeanutsPack_init0(JNIEnv* env, jclass, jstring python_home) {
    const std::string home = copy_string(env, python_home);
    return dm_pack_init(home.c_str());
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_nierrecomp_PeanutsPack_run0(JNIEnv* env, jclass, jstring tool, jobjectArray args,
                                           jobjectArray env_pairs, jstring log_path) {
    const std::string tool_path = copy_string(env, tool);
    const std::string log = copy_string(env, log_path);
    std::vector<std::string> arg_strings = copy_array(env, args);
    std::vector<std::string> env_strings = copy_array(env, env_pairs);
    std::vector<char*> argv;
    argv.reserve(arg_strings.size());
    for (std::string& value : arg_strings) argv.push_back(value.data());
    std::vector<const char*> environment;
    environment.reserve(env_strings.size() + 1);
    for (const std::string& value : env_strings) environment.push_back(value.c_str());
    environment.push_back(nullptr);
    return dm_pack_run(tool_path.c_str(), static_cast<int>(argv.size()), argv.data(),
                       env_pairs ? environment.data() : nullptr, log_path ? log.c_str() : nullptr);
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_nierrecomp_PeanutsPack_interrupt0(JNIEnv*, jclass) {
    return dm_pack_interrupt();
}
