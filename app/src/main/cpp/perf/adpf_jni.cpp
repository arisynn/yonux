#include <android/log.h>
#include <cstdint>
#include <dlfcn.h>
#include <jni.h>
#include <unistd.h>

#define LOG_TAG "YonuxADPF"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

namespace {
struct APerformanceHintManager;
struct APerformanceHintSession;

using PFN_getManager = APerformanceHintManager *(*)();
using PFN_createSession = APerformanceHintSession *(*)(
    APerformanceHintManager *, const int32_t *, size_t, int64_t);
using PFN_reportActualWorkDuration = int (*)(APerformanceHintSession *, int64_t);
using PFN_closeSession = void (*)(APerformanceHintSession *);

APerformanceHintSession *g_session = nullptr;
PFN_reportActualWorkDuration g_report = nullptr;
PFN_closeSession g_close = nullptr;
} // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_io_yonuxos_x11_AdpfNative_nativeStartSession(
    JNIEnv *, jclass, jint render_tid, jlong target_duration_ns) {
    /* ADPF requires TIDs to belong to THIS process's thread group; child PIDs cause EINVAL. */
    if (render_tid <= 0) return JNI_FALSE;

    void *lib = dlopen("libandroid.so", RTLD_NOW | RTLD_LOCAL);
    if (!lib) return JNI_FALSE;

    auto get_mgr = reinterpret_cast<PFN_getManager>(dlsym(lib, "APerformanceHint_getManager"));
    auto create_sess = reinterpret_cast<PFN_createSession>(dlsym(lib, "APerformanceHint_createSession"));
    g_report = reinterpret_cast<PFN_reportActualWorkDuration>(
        dlsym(lib, "APerformanceHint_reportActualWorkDuration"));
    g_close = reinterpret_cast<PFN_closeSession>(dlsym(lib, "APerformanceHint_closeSession"));

    if (!get_mgr || !create_sess || !g_report || !g_close) {
        LOGI("ADPF symbols unavailable on this Android API level; skipping hint session");
        return JNI_FALSE;
    }
    APerformanceHintManager *mgr = get_mgr();
    if (!mgr) return JNI_FALSE;

    int32_t tids[1] = { static_cast<int32_t>(render_tid) };
    g_session = create_sess(mgr, tids, 1, static_cast<int64_t>(target_duration_ns));
    if (!g_session) {
        LOGI("APerformanceHint_createSession rejected tid=%d (pid=%d)", render_tid, getpid());
        return JNI_FALSE;
    }
    LOGI("ADPF session active for :x11 tid=%d target=%lldns", render_tid, (long long)target_duration_ns);
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_io_yonuxos_x11_AdpfNative_nativeReportWorkDuration(JNIEnv *, jclass, jlong duration_ns) {
    if (g_session && g_report) {
        g_report(g_session, static_cast<int64_t>(duration_ns));
    }
}

extern "C" JNIEXPORT void JNICALL
Java_io_yonuxos_x11_AdpfNative_nativeCloseSession(JNIEnv *, jclass) {
    if (g_session && g_close) {
        g_close(g_session);
        g_session = nullptr;
    }
}
