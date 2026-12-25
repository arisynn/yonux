#include <android/log.h>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <dlfcn.h>
#include <jni.h>
#include <unistd.h>

#define LOG_TAG "YonuxVkProxy"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

namespace {
struct VkApplicationInfoMinimal {
    int32_t sType;
    const void *pNext;
    const char *pApplicationName;
    uint32_t applicationVersion;
    const char *pEngineName;
    uint32_t engineVersion;
    uint32_t apiVersion;
};

struct VkInstanceCreateInfoMinimal {
    int32_t sType;
    const void *pNext;
    uint32_t flags;
    const VkApplicationInfoMinimal *pApplicationInfo;
    uint32_t enabledLayerCount;
    const char *const *ppEnabledLayerNames;
    uint32_t enabledExtensionCount;
    const char *const *ppEnabledExtensionNames;
};

struct VkPhysicalDevicePropertiesMinimal {
    uint32_t apiVersion;
    uint32_t driverVersion;
    uint32_t vendorID;
    uint32_t deviceID;
    uint32_t deviceType;
    char deviceName[256];
    uint8_t pipelineCacheUUID[16];
    uint8_t padding[1024];
};

using PFN_vkCreateInstance = int32_t (*)(const VkInstanceCreateInfoMinimal *, const void *, void **);
using PFN_vkDestroyInstance = void (*)(void *, const void *);
using PFN_vkEnumeratePhysicalDevices = int32_t (*)(void *, uint32_t *, void **);
using PFN_vkGetPhysicalDeviceProperties = void (*)(void *, VkPhysicalDevicePropertiesMinimal *);
} // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_io_yonuxos_x11_VkProxyNative_nativeProbeHostVulkan(JNIEnv *env, jclass) {
    bool has_kgsl = (access("/dev/kgsl-3d0", R_OK | W_OK) == 0);
    bool has_dma_heap = (access("/dev/dma_heap/system", R_OK) == 0);

    void *vk = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
    if (!vk) {
        char buf[256];
        snprintf(buf, sizeof(buf),
                 "{\"available\":false,\"hasKgsl\":%s,\"hasDmaHeap\":%s,\"vendorId\":0,\"apiMajor\":0,\"apiMinor\":0,\"deviceName\":\"none\"}",
                 has_kgsl ? "true" : "false",
                 has_dma_heap ? "true" : "false");
        return env->NewStringUTF(buf);
    }

    auto vkCreateInstance = reinterpret_cast<PFN_vkCreateInstance>(dlsym(vk, "vkCreateInstance"));
    auto vkDestroyInstance = reinterpret_cast<PFN_vkDestroyInstance>(dlsym(vk, "vkDestroyInstance"));
    auto vkEnumeratePhysicalDevices = reinterpret_cast<PFN_vkEnumeratePhysicalDevices>(dlsym(vk, "vkEnumeratePhysicalDevices"));
    auto vkGetPhysicalDeviceProperties = reinterpret_cast<PFN_vkGetPhysicalDeviceProperties>(dlsym(vk, "vkGetPhysicalDeviceProperties"));

    uint32_t vendor_id = 0, api_major = 0, api_minor = 0;
    char dev_name[256] = "unknown";
    bool available = false;

    if (vkCreateInstance && vkDestroyInstance && vkEnumeratePhysicalDevices && vkGetPhysicalDeviceProperties) {
        VkApplicationInfoMinimal app{};
        app.sType = 0; /* VK_STRUCTURE_TYPE_APPLICATION_INFO */
        app.pApplicationName = "Yonux";
        app.apiVersion = (1u << 22) | (1u << 12); /* Vulkan 1.1 */

        VkInstanceCreateInfoMinimal ci{};
        ci.sType = 1; /* VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO */
        ci.pApplicationInfo = &app;

        void *instance = nullptr;
        if (vkCreateInstance(&ci, nullptr, &instance) == 0 && instance != nullptr) {
            uint32_t count = 1;
            void *pdev = nullptr;
            if (vkEnumeratePhysicalDevices(instance, &count, &pdev) >= 0 && count > 0 && pdev != nullptr) {
                VkPhysicalDevicePropertiesMinimal props{};
                vkGetPhysicalDeviceProperties(pdev, &props);
                vendor_id = props.vendorID;
                api_major = (props.apiVersion >> 22) & 0x7fu;
                api_minor = (props.apiVersion >> 12) & 0x3ffu;
                strncpy(dev_name, props.deviceName, sizeof(dev_name) - 1);
                for (char *p = dev_name; *p; ++p) {
                    if (*p == '"' || *p == '\\') *p = ' ';
                }
                available = true;
            }
            vkDestroyInstance(instance, nullptr);
        }
    }
    dlclose(vk);

    char out[512];
    snprintf(out, sizeof(out),
             "{\"available\":%s,\"hasKgsl\":%s,\"hasDmaHeap\":%s,\"vendorId\":%u,\"apiMajor\":%u,\"apiMinor\":%u,\"deviceName\":\"%s\"}",
             available ? "true" : "false",
             has_kgsl ? "true" : "false",
             has_dma_heap ? "true" : "false",
             vendor_id, api_major, api_minor, dev_name);
    LOGI("Probe result: %s", out);
    return env->NewStringUTF(out);
}

#include <adrenotools/driver.h>

extern "C" JNIEXPORT jboolean JNICALL
Java_io_yonuxos_x11_VkProxyNative_nativeLoadCustomAdrenoDriver(
    JNIEnv *env, jclass,
    jstring tmp_lib_dir_j,
    jstring hook_lib_dir_j,
    jstring custom_driver_dir_j,
    jstring custom_driver_name_j) {
    const char *tmp_dir = tmp_lib_dir_j ? env->GetStringUTFChars(tmp_lib_dir_j, nullptr) : nullptr;
    const char *hook_dir = hook_lib_dir_j ? env->GetStringUTFChars(hook_lib_dir_j, nullptr) : nullptr;
    const char *drv_dir = custom_driver_dir_j ? env->GetStringUTFChars(custom_driver_dir_j, nullptr) : nullptr;
    const char *drv_name = custom_driver_name_j ? env->GetStringUTFChars(custom_driver_name_j, nullptr) : nullptr;

    void *handle = adrenotools_open_libvulkan(
        RTLD_NOW,
        ADRENOTOOLS_DRIVER_CUSTOM,
        tmp_dir,
        hook_dir,
        drv_dir,
        drv_name,
        nullptr,
        nullptr
    );

    bool ok = (handle != nullptr);
    LOGI("adrenotools_open_libvulkan(%s/%s) -> %s",
         drv_dir ? drv_dir : "",
         drv_name ? drv_name : "",
         ok ? "LOADED" : "FAILED");

    if (tmp_dir) env->ReleaseStringUTFChars(tmp_lib_dir_j, tmp_dir);
    if (hook_dir) env->ReleaseStringUTFChars(hook_lib_dir_j, hook_dir);
    if (drv_dir) env->ReleaseStringUTFChars(custom_driver_dir_j, drv_dir);
    if (drv_name) env->ReleaseStringUTFChars(custom_driver_name_j, drv_name);
    return ok ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_io_yonuxos_x11_VkProxyNative_nativeSetAdrenoTurbo(JNIEnv *, jclass, jboolean turbo) {
    adrenotools_set_turbo(turbo == JNI_TRUE);
}
