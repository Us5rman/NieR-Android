#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>

#if defined(__ANDROID__)
#include <dlfcn.h>
#include <fcntl.h>
#include <unistd.h>
#endif

#include "nvn_vk.h"
#include "platform.h"

namespace nx::nvn {

namespace {

constexpr int kStructLoaderInstance = 47;
constexpr int kStructLoaderDevice = 48;
constexpr int kLinkInfo = 0;

struct InstanceLink {
    InstanceLink* next;
    PFN_vkGetInstanceProcAddr next_gipa;
    void* next_physical_proc;
};

struct InstanceInfo {
    VkStructureType type;
    const void* next;
    int function;
    InstanceLink* link;
};

struct DeviceLink {
    DeviceLink* next;
    PFN_vkGetInstanceProcAddr next_gipa;
    PFN_vkGetDeviceProcAddr next_gdpa;
};

struct DeviceInfo {
    VkStructureType type;
    const void* next;
    int function;
    DeviceLink* link;
};

PFN_vkGetInstanceProcAddr g_gipa = nullptr;
PFN_vkCreateInstance g_create_instance = nullptr;
PFN_vkCreateDevice g_create_device = nullptr;
bool g_active = false;

}  // namespace

bool bcn_layer_open() {
#if defined(__ANDROID__)
    const char* e = std::getenv("NX_BCN_LAYER");
    if (!e || e[0] == '0') return false;
    if (g_active) return true;
    const char* debug = std::getenv("NX_DEBUG");
    if (debug && debug[0] == '1') {
        setenv("BCN_LAYER_LOG_LEVEL", "debug", 0);
        const std::string path = plat::data_root() + "/bcn_layer.log";
        std::rename(path.c_str(), (path + ".prev").c_str());
        const int fd = open(path.c_str(), O_WRONLY | O_CREAT | O_TRUNC, 0644);
        if (fd >= 0) {
            dup2(fd, STDERR_FILENO);
            close(fd);
            setvbuf(stderr, nullptr, _IONBF, 0);
        }
    }
    void* lib = dlopen("libbcn_layer.so", RTLD_NOW | RTLD_LOCAL);
    if (!lib) {
        log("nvn/vk: BCn layer: libbcn_layer.so not loaded (%s)", dlerror());
        return false;
    }
    g_gipa = reinterpret_cast<PFN_vkGetInstanceProcAddr>(dlsym(lib, "BCnLayer_GetInstanceProcAddr"));
    g_create_instance = reinterpret_cast<PFN_vkCreateInstance>(dlsym(lib, "BCnLayer_CreateInstance"));
    g_create_device = reinterpret_cast<PFN_vkCreateDevice>(dlsym(lib, "BCnLayer_CreateDevice"));
    if (!g_gipa || !g_create_instance || !g_create_device) {
        log("nvn/vk: BCn layer: entry points missing, layer not used");
        g_gipa = nullptr;
        return false;
    }
    g_active = true;
    log("nvn/vk: BCn layer loaded (BC textures transcoded on the GPU)");
    return true;
#else
    return false;
#endif
}

void bcn_layer_close() {
    g_active = false;
}

bool bcn_layer_active() {
    return g_active;
}

PFN_vkGetInstanceProcAddr bcn_layer_gipa() {
    return g_gipa;
}

VkResult bcn_layer_create_instance(PFN_vkGetInstanceProcAddr next_gipa, const VkInstanceCreateInfo* ci,
                                   VkInstance* out) {
    InstanceLink link{nullptr, next_gipa, nullptr};
    InstanceInfo info{VkStructureType(kStructLoaderInstance), ci->pNext, kLinkInfo, &link};
    VkInstanceCreateInfo copy = *ci;
    copy.pNext = &info;
    return g_create_instance(&copy, nullptr, out);
}

VkResult bcn_layer_create_device(PFN_vkGetInstanceProcAddr next_gipa, PFN_vkGetDeviceProcAddr next_gdpa,
                                 VkPhysicalDevice physical, const VkDeviceCreateInfo* ci, VkDevice* out) {
    DeviceLink link{nullptr, next_gipa, next_gdpa};
    DeviceInfo info{VkStructureType(kStructLoaderDevice), ci->pNext, kLinkInfo, &link};
    VkDeviceCreateInfo copy = *ci;
    copy.pNext = &info;
    return g_create_device(physical, &copy, nullptr, out);
}

}  // namespace nx::nvn
