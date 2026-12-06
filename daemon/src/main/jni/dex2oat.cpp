#include <fcntl.h>
#include <limits.h>
#include <jni.h>
#include <sched.h>
#include <stdlib.h>
#include <sys/mount.h>
#include <sys/wait.h>
#include <unistd.h>

#include <string>

#include "logging.h"

// Lightweight RAII wrapper to prevent FD leaks
struct UniqueFd {
    int fd;
    explicit UniqueFd(int fd) : fd(fd) {}
    ~UniqueFd() {
        if (fd >= 0) close(fd);
    }
    operator int() const { return fd; }
};

namespace {
struct ScopedUtfChars {
    JNIEnv *env;
    jstring value;
    const char *chars;

    ScopedUtfChars(JNIEnv *env, jstring value)
        : env(env), value(value), chars(value ? env->GetStringUTFChars(value, nullptr) : nullptr) {}
    ~ScopedUtfChars() {
        if (chars) env->ReleaseStringUTFChars(value, chars);
    }
};

bool BindMountReadOnly(const char *source, const char *target) {
    if (!source || !source[0] || !target || !target[0]) return true;
    if (mount(source, target, nullptr, MS_BIND, nullptr) != 0) {
        PLOGE("bind mount %s -> %s", source, target);
        return false;
    }
    if (mount(nullptr, target, nullptr, MS_BIND | MS_REMOUNT | MS_RDONLY, nullptr) != 0) {
        PLOGE("remount read-only %s", target);
        umount(target);
        return false;
    }
    return true;
}

bool UnmountIfMounted(const char *target) {
    if (!target || !target[0]) return true;
    if (umount(target) == 0 || errno == EINVAL || errno == ENOENT) return true;
    PLOGE("unmount %s", target);
    return false;
}
}  // namespace

extern "C" JNIEXPORT jboolean JNICALL Java_org_aevix_daemon_env_Dex2OatServer_doMountNative(
    JNIEnv *env, jobject, jboolean enabled, jstring r32, jstring d32, jstring r64, jstring d64) {
    char dex2oat32[PATH_MAX] = {};
    char dex2oat64[PATH_MAX] = {};
    const bool has32 = realpath("bin/dex2oat32", dex2oat32) != nullptr;
    const bool has64 = realpath("bin/dex2oat64", dex2oat64) != nullptr;
    if (!has32) LOGI("No 32-bit dex2oat wrapper; leaving 32-bit dex2oat alone");
    if (!has64) PLOGE("resolve realpath for bin/dex2oat64");

    ScopedUtfChars r32p(env, r32);
    if (env->ExceptionCheck()) return JNI_FALSE;
    ScopedUtfChars d32p(env, d32);
    if (env->ExceptionCheck()) return JNI_FALSE;
    ScopedUtfChars r64p(env, r64);
    if (env->ExceptionCheck()) return JNI_FALSE;
    ScopedUtfChars d64p(env, d64);
    if (env->ExceptionCheck()) return JNI_FALSE;

    const pid_t pid = fork();
    if (pid < 0) {
        PLOGE("fork dex2oat mount helper");
        return JNI_FALSE;
    }
    if (pid > 0) {
        int status = 0;
        pid_t waited;
        do {
            waited = waitpid(pid, &status, 0);
        } while (waited < 0 && errno == EINTR);
        if (waited < 0) {
            PLOGE("waitpid dex2oat mount helper");
            return JNI_FALSE;
        }
        if (!WIFEXITED(status) || WEXITSTATUS(status) != 0) {
            LOGE("dex2oat mount helper exited with status %d", status);
            return JNI_FALSE;
        }
        return JNI_TRUE;
    }

    UniqueFd ns(open("/proc/1/ns/mnt", O_RDONLY | O_CLOEXEC));
    if (ns < 0 || setns(ns, CLONE_NEWNS) != 0) {
        PLOGE("enter init mount namespace");
        _exit(1);
    }

    const char *targets[] = {r32p.chars, d32p.chars, r64p.chars, d64p.chars};
    const char *sources[] = {has32 ? dex2oat32 : nullptr, has32 ? dex2oat32 : nullptr,
                             has64 ? dex2oat64 : nullptr, has64 ? dex2oat64 : nullptr};

    if (enabled) {
        if (!has64) {
            LOGE("Cannot enable dex2oat wrapper without bin/dex2oat64");
            _exit(1);
        }
        LOGI("Enable dex2oat wrapper");
        bool mounted[4] = {};
        for (size_t i = 0; i < 4; ++i) {
            if (!targets[i] || !targets[i][0] || !sources[i]) continue;
            if (!BindMountReadOnly(sources[i], targets[i])) {
                for (size_t j = i; j > 0; --j) {
                    if (mounted[j - 1] && !UnmountIfMounted(targets[j - 1])) {
                        LOGE("failed to roll back dex2oat mount %s", targets[j - 1]);
                    }
                }
                _exit(1);
            }
            mounted[i] = true;
        }
    } else {
        LOGI("Disable dex2oat wrapper");
        bool unmount_ok = true;
        for (const char *target : targets) {
            if (!UnmountIfMounted(target)) unmount_ok = false;
        }
        if (!unmount_ok) _exit(1);
        // Never restore a globally visible compiler property. The wrapper owns the
        // per-invocation flag, including when it is later disabled for SELinux compatibility.
    }

    // Run resetprop separately: its exit status must not be mistaken for the mount helper's result.
    const pid_t resetprop_pid = fork();
    if (resetprop_pid < 0) {
        PLOGE("fork resetprop");
    } else if (resetprop_pid == 0) {
        execlp("resetprop", "resetprop", "--delete", "dalvik.vm.dex2oat-flags", nullptr);
        PLOGE("exec resetprop");
        _exit(127);
    } else {
        int resetprop_status = 0;
        pid_t waited;
        do {
            waited = waitpid(resetprop_pid, &resetprop_status, 0);
        } while (waited < 0 && errno == EINTR);
        if (waited < 0) {
            PLOGE("waitpid resetprop");
        } else if (!WIFEXITED(resetprop_status) || WEXITSTATUS(resetprop_status) != 0) {
            LOGW("resetprop failed with status %d after dex2oat mount operation", resetprop_status);
        }
    }

    // The mount/unmount result was already established above; resetprop is best-effort.
    _exit(0);
}

static int setsockcreatecon_raw(const char *context) {
    std::string path = "/proc/self/task/" + std::to_string(gettid()) + "/attr/sockcreate";
    UniqueFd fd(open(path.c_str(), O_RDWR | O_CLOEXEC));
    if (fd < 0) return -1;

    int ret;
    if (context) {
        do {
            ret = write(fd, context, strlen(context) + 1);
        } while (ret < 0 && errno == EINTR);
    } else {
        do {
            ret = write(fd, nullptr, 0);  // clear
        } while (ret < 0 && errno == EINTR);
    }
    return ret < 0 ? -1 : 0;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_aevix_daemon_env_Dex2OatServer_setSockCreateContext(JNIEnv *env, jclass,
                                                                     jstring contextStr) {
    const char *context = contextStr ? env->GetStringUTFChars(contextStr, nullptr) : nullptr;
    if (contextStr && !context) {
        // Only OutOfMemoryError puts us here, and it is pending: returning into Java with it still
        // set would surface it at the next unrelated call.
        env->ExceptionClear();
        return false;
    }
    int ret = setsockcreatecon_raw(context);
    if (context) env->ReleaseStringUTFChars(contextStr, context);
    return ret == 0;
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_aevix_daemon_env_Dex2OatServer_getSockPath(JNIEnv *env, jobject) {
    return env->NewStringUTF("5291374ceda0aef7c5d86cd2a4f6a3ac\0");
}
