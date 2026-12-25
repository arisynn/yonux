#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <pty.h>
#include <signal.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

static void set_cloexec(int fd) {
    int flags = fcntl(fd, F_GETFD);
    if (flags >= 0) fcntl(fd, F_SETFD, flags | FD_CLOEXEC);
}

JNIEXPORT jintArray JNICALL
Java_io_yonuxos_service_PtyNative_createSubprocess(
    JNIEnv *env, jclass clazz,
    jstring cmd_j, jstring cwd_j,
    jobjectArray args_j, jobjectArray env_j,
    jint rows, jint cols) {
    (void)clazz;
    const char *cmd = (*env)->GetStringUTFChars(env, cmd_j, NULL);
    const char *cwd = cwd_j ? (*env)->GetStringUTFChars(env, cwd_j, NULL) : NULL;

    int argc = args_j ? (*env)->GetArrayLength(env, args_j) : 0;
    char **argv = calloc((size_t)argc + 2, sizeof(char *));
    argv[0] = strdup(cmd ? cmd : "/system/bin/sh");
    for (int i = 0; i < argc; ++i) {
        jstring s = (jstring)(*env)->GetObjectArrayElement(env, args_j, i);
        const char *cs = (*env)->GetStringUTFChars(env, s, NULL);
        argv[i + 1] = strdup(cs);
        (*env)->ReleaseStringUTFChars(env, s, cs);
        (*env)->DeleteLocalRef(env, s);
    }

    int envc = env_j ? (*env)->GetArrayLength(env, env_j) : 0;
    char **envp = calloc((size_t)envc + 1, sizeof(char *));
    for (int i = 0; i < envc; ++i) {
        jstring s = (jstring)(*env)->GetObjectArrayElement(env, env_j, i);
        const char *cs = (*env)->GetStringUTFChars(env, s, NULL);
        envp[i] = strdup(cs);
        (*env)->ReleaseStringUTFChars(env, s, cs);
        (*env)->DeleteLocalRef(env, s);
    }

    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    ws.ws_row = (unsigned short)(rows > 0 ? rows : 24);
    ws.ws_col = (unsigned short)(cols > 0 ? cols : 80);

    int master_fd = -1;
    int slave_fd = -1;
    if (openpty(&master_fd, &slave_fd, NULL, NULL, &ws) != 0) {
        if (cwd) (*env)->ReleaseStringUTFChars(env, cwd_j, cwd);
        (*env)->ReleaseStringUTFChars(env, cmd_j, cmd);
        for (int i = 0; argv[i]; ++i) free(argv[i]);
        free(argv);
        for (int i = 0; envp[i]; ++i) free(envp[i]);
        free(envp);
        return NULL;
    }

    struct termios tio;
    if (tcgetattr(slave_fd, &tio) == 0) {
        tio.c_iflag |= IUTF8;
        tcsetattr(slave_fd, TCSANOW, &tio);
    }

    set_cloexec(master_fd);
    pid_t pid = fork();
    if (pid < 0) {
        close(master_fd);
        close(slave_fd);
        if (cwd) (*env)->ReleaseStringUTFChars(env, cwd_j, cwd);
        (*env)->ReleaseStringUTFChars(env, cmd_j, cmd);
        for (int i = 0; argv[i]; ++i) free(argv[i]);
        free(argv);
        for (int i = 0; envp[i]; ++i) free(envp[i]);
        free(envp);
        return NULL;
    }

    if (pid == 0) {
        close(master_fd);
        setsid();
        ioctl(slave_fd, TIOCSCTTY, 0);
        dup2(slave_fd, STDIN_FILENO);
        dup2(slave_fd, STDOUT_FILENO);
        dup2(slave_fd, STDERR_FILENO);
        if (slave_fd > STDERR_FILENO) close(slave_fd);

        if (cwd && cwd[0] != '\0') {
            (void)chdir(cwd);
        }
        execve(argv[0], argv, envp);
        _exit(127);
    }

    close(slave_fd);
    if (cwd) (*env)->ReleaseStringUTFChars(env, cwd_j, cwd);
    (*env)->ReleaseStringUTFChars(env, cmd_j, cmd);
    for (int i = 0; argv[i]; ++i) free(argv[i]);
    free(argv);
    for (int i = 0; envp[i]; ++i) free(envp[i]);
    free(envp);

    jint out[2] = { master_fd, (jint)pid };
    jintArray arr = (*env)->NewIntArray(env, 2);
    (*env)->SetIntArrayRegion(env, arr, 0, 2, out);
    return arr;
}

JNIEXPORT void JNICALL
Java_io_yonuxos_service_PtyNative_setPtyWindowSize(
    JNIEnv *env, jclass clazz, jint fd, jint rows, jint cols) {
    (void)env; (void)clazz;
    if (fd < 0) return;
    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    ws.ws_row = (unsigned short)(rows > 0 ? rows : 24);
    ws.ws_col = (unsigned short)(cols > 0 ? cols : 80);
    ioctl(fd, TIOCSWINSZ, &ws);
}

JNIEXPORT jint JNICALL
Java_io_yonuxos_service_PtyNative_waitFor(
    JNIEnv *env, jclass clazz, jint pid) {
    (void)env; (void)clazz;
    int status = 0;
    while (waitpid((pid_t)pid, &status, 0) < 0) {
        if (errno != EINTR) return -1;
    }
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
    return -1;
}

JNIEXPORT void JNICALL
Java_io_yonuxos_service_PtyNative_sendSignal(
    JNIEnv *env, jclass clazz, jint pid, jint sig) {
    (void)env; (void)clazz;
    if (pid > 0) kill((pid_t)pid, sig);
}

JNIEXPORT void JNICALL
Java_io_yonuxos_service_PtyNative_closeFd(
    JNIEnv *env, jclass clazz, jint fd) {
    (void)env; (void)clazz;
    if (fd >= 0) close(fd);
}
