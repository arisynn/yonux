#include <android/hardware_buffer.h>
#include <android/log.h>
#include <android/native_window_jni.h>
#include <atomic>
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <jni.h>
#include <mutex>
#include <poll.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <thread>
#include <unistd.h>

#define LOG_TAG "YonuxXlorie"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

namespace {
std::mutex g_mutex;
ANativeWindow *g_window = nullptr;
std::atomic<bool> g_running{false};
int g_listen_fd = -1;
int g_width = 1280;
int g_height = 720;
int g_dpi = 240;
char g_socket_path[256] = {0};

void wait_explicit_fence_fd(int fence_fd, int timeout_ms = 16) {
    if (fence_fd < 0) return;
    struct pollfd pfd{};
    pfd.fd = fence_fd;
    pfd.events = POLLIN;
    (void)poll(&pfd, 1, timeout_ms);
    close(fence_fd);
}

void cleanup_locked() {
    g_running.store(false);
    if (g_listen_fd >= 0) {
        shutdown(g_listen_fd, SHUT_RDWR);
        close(g_listen_fd);
        g_listen_fd = -1;
    }
    if (g_socket_path[0] != '\0') {
        unlink(g_socket_path);
        g_socket_path[0] = '\0';
    }
    if (g_window != nullptr) {
        ANativeWindow_release(g_window);
        g_window = nullptr;
    }
}
} // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_io_yonuxos_x11_XlorieNative_nativeStartServer(
    JNIEnv *env, jclass, jstring socket_dir_j, jint display_num, jint width, jint height, jint dpi) {
    std::lock_guard<std::mutex> lock(g_mutex);
    cleanup_locked();

    const char *dir = env->GetStringUTFChars(socket_dir_j, nullptr);
    char x11_dir[256];
    snprintf(x11_dir, sizeof(x11_dir), "%s/.X11-unix", dir);
    mkdir(x11_dir, 0770);
    snprintf(g_socket_path, sizeof(g_socket_path), "%s/X%d", x11_dir, display_num);
    env->ReleaseStringUTFChars(socket_dir_j, dir);

    unlink(g_socket_path);
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return JNI_FALSE;

    struct sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    strncpy(addr.sun_path, g_socket_path, sizeof(addr.sun_path) - 1);
    if (bind(fd, reinterpret_cast<struct sockaddr *>(&addr), sizeof(addr)) != 0 ||
        listen(fd, 16) != 0) {
        close(fd);
        unlink(g_socket_path);
        return JNI_FALSE;
    }

    g_listen_fd = fd;
    g_width = width;
    g_height = height;
    g_dpi = dpi;
    g_running.store(true);
    LOGI("Yonux Xlorie listener active at %s (%dx%d @ %d dpi)", g_socket_path, g_width, g_height, g_dpi);
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_io_yonuxos_x11_XlorieNative_nativeAttachSurface(
    JNIEnv *env, jclass, jobject surface, jint width, jint height) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_window != nullptr) {
        ANativeWindow_release(g_window);
        g_window = nullptr;
    }
    if (surface != nullptr) {
        g_window = ANativeWindow_fromSurface(env, surface);
        g_width = width;
        g_height = height;
        if (g_window != nullptr) {
            ANativeWindow_setBuffersGeometry(g_window, g_width, g_height, WINDOW_FORMAT_RGBA_8888);
        }
    }
}

extern "C" JNIEXPORT void JNICALL
Java_io_yonuxos_x11_XlorieNative_nativeDetachSurface(JNIEnv *, jclass) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_window != nullptr) {
        ANativeWindow_release(g_window);
        g_window = nullptr;
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_yonuxos_x11_XlorieNative_nativeWaitFenceFd(JNIEnv *, jclass, jint fence_fd, jint timeout_ms) {
    if (fence_fd < 0) return JNI_FALSE;
    wait_explicit_fence_fd(fence_fd, timeout_ms);
    return JNI_TRUE;
}

extern "C" JNIEXPORT jint JNICALL
Java_io_yonuxos_x11_XlorieNative_nativeGetRenderTid(JNIEnv *, jclass) {
    return static_cast<jint>(gettid());
}

extern "C" JNIEXPORT void JNICALL
Java_io_yonuxos_x11_XlorieNative_nativeShutdown(JNIEnv *, jclass) {
    std::lock_guard<std::mutex> lock(g_mutex);
    cleanup_locked();
    LOGI("Yonux Xlorie bridge torn down cleanly");
}
