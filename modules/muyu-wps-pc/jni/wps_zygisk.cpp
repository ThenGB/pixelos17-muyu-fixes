#include <android/log.h>
#include <errno.h>
#include <jni.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/un.h>
#include <unistd.h>

#include "zygisk.hpp"

#define LOG_TAG "MuyuWpsZygisk"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

static const char *kPropCtlSock = "/dev/msl/rdp/.propctl";

static void (*orig_native_set)(JNIEnv *, jclass, jstring, jstring) = nullptr;
static jstring (*orig_native_get)(JNIEnv *, jclass, jstring, jstring) = nullptr;
static jint (*orig_native_get_int)(JNIEnv *, jclass, jstring, jint) = nullptr;
static jboolean (*orig_native_get_bool)(JNIEnv *, jclass, jstring, jboolean) = nullptr;
static jobjectArray (*orig_unix_list0)(JNIEnv *, jobject, jobject) = nullptr;

static jobjectArray hooked_unix_list0(JNIEnv *env, jobject thiz, jobject jfile) {
    jobjectArray res = orig_unix_list0 ? orig_unix_list0(env, thiz, jfile) : nullptr;
    if (res != nullptr || jfile == nullptr) {
        return res;
    }
    // On Android 11–17 AOSP, File.listFiles() on /storage/emulated/0/Android/data or /Android/obb
    // returns null even with MANAGE_EXTERNAL_STORAGE. MSLgRdp's Utils.traverseFolder5 crashes with
    // NPE when listFiles() returns null. Return an empty String[0] for restricted external dirs!
    jclass fileCls = env->FindClass("java/io/File");
    if (!fileCls) return nullptr;
    jmethodID getPathMid = env->GetMethodID(fileCls, "getPath", "()Ljava/lang/String;");
    jmethodID isDirMid = env->GetMethodID(fileCls, "isDirectory", "()Z");
    if (!getPathMid || !isDirMid) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }
    jboolean isDir = env->CallBooleanMethod(jfile, isDirMid);
    if (env->ExceptionCheck()) { env->ExceptionClear(); return nullptr; }
    if (!isDir) return nullptr;

    jstring jpath = (jstring)env->CallObjectMethod(jfile, getPathMid);
    if (env->ExceptionCheck() || !jpath) { if (env->ExceptionCheck()) env->ExceptionClear(); return nullptr; }
    const char *path = env->GetStringUTFChars(jpath, nullptr);
    bool isExtStorage = false;
    if (path != nullptr) {
        isExtStorage = (strncmp(path, "/storage/", 9) == 0 ||
                        strncmp(path, "/sdcard", 7) == 0 ||
                        strncmp(path, "/mnt/", 5) == 0);
        env->ReleaseStringUTFChars(jpath, path);
    }
    if (!isExtStorage) return nullptr;

    jclass strCls = env->FindClass("java/lang/String");
    if (!strCls) return nullptr;
    return env->NewObjectArray(0, strCls, nullptr);
}

static bool is_mslg_prop(const char *key) {
    if (!key) return false;
    return strncmp(key, "sys.mslg.", 9) == 0 ||
           strncmp(key, "vendor.mslg.", 12) == 0 ||
           strncmp(key, "ro.vendor.mslg.", 15) == 0 ||
           strcmp(key, "sys.install.optimg") == 0 ||
           strcmp(key, "sys.uninstall.optimg") == 0 ||
           strcmp(key, "vendor.mslgrootfs.isready") == 0 ||
           strcmp(key, "vendor.setup.mslgrootfs") == 0 ||
           strcmp(key, "persist.vendor.unzip.mslgrootfs") == 0;
}

static bool propctl_rpc(const char *req, char *out_buf, size_t out_sz) {
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) {
        LOGW("socket() failed: %s", strerror(errno));
        return false;
    }
    struct timeval tv;
    tv.tv_sec = 8;
    tv.tv_usec = 0;
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    strncpy(addr.sun_path, kPropCtlSock, sizeof(addr.sun_path) - 1);

    if (connect(fd, reinterpret_cast<struct sockaddr *>(&addr), sizeof(addr)) < 0) {
        LOGW("connect(%s) failed for '%s': %s", kPropCtlSock, req, strerror(errno));
        close(fd);
        return false;
    }

    size_t len = strlen(req);
    size_t sent = 0;
    while (sent < len) {
        ssize_t w = write(fd, req + sent, len - sent);
        if (w <= 0) break;
        sent += static_cast<size_t>(w);
    }

    ssize_t r = read(fd, out_buf, out_sz - 1);
    close(fd);
    if (r > 0) {
        out_buf[r] = '\0';
        while (r > 0 && (out_buf[r - 1] == '\n' || out_buf[r - 1] == '\r')) {
            out_buf[--r] = '\0';
        }
        return true;
    }
    out_buf[0] = '\0';
    return false;
}

static bool get_prop_from_daemon(const char *key, char *val_out, size_t val_sz) {
    char req[256], resp[512];
    snprintf(req, sizeof(req), "GET %s\n", key);
    if (propctl_rpc(req, resp, sizeof(resp)) && strncmp(resp, "VAL=", 4) == 0) {
        strncpy(val_out, resp + 4, val_sz - 1);
        val_out[val_sz - 1] = '\0';
        return true;
    }
    return false;
}

static void hooked_native_set(JNIEnv *env, jclass clazz, jstring jkey, jstring jval) {
    if (jkey != nullptr) {
        const char *key = env->GetStringUTFChars(jkey, nullptr);
        if (key != nullptr) {
            if (is_mslg_prop(key)) {
                const char *val = (jval != nullptr) ? env->GetStringUTFChars(jval, nullptr) : "";
                char req[512], resp[128];
                snprintf(req, sizeof(req), "SET %s=%s\n", key, val ? val : "");
                bool ok = propctl_rpc(req, resp, sizeof(resp));
                LOGI("SET %s=%s -> %s (%s)", key, val ? val : "", ok ? "OK" : "ERR", resp);
                if (jval != nullptr && val != nullptr) {
                    env->ReleaseStringUTFChars(jval, val);
                }
                env->ReleaseStringUTFChars(jkey, key);
                return;
            }
            env->ReleaseStringUTFChars(jkey, key);
        }
    }
    if (orig_native_set != nullptr) {
        orig_native_set(env, clazz, jkey, jval);
    }
}

static jstring hooked_native_get(JNIEnv *env, jclass clazz, jstring jkey, jstring jdef) {
    if (jkey != nullptr) {
        const char *key = env->GetStringUTFChars(jkey, nullptr);
        if (key != nullptr) {
            if (is_mslg_prop(key)) {
                char val[256];
                if (get_prop_from_daemon(key, val, sizeof(val))) {
                    LOGI("GET %s -> '%s'", key, val);
                    env->ReleaseStringUTFChars(jkey, key);
                    if (val[0] == '\0' && jdef != nullptr) {
                        return jdef;
                    }
                    return env->NewStringUTF(val);
                }
                env->ReleaseStringUTFChars(jkey, key);
                return jdef != nullptr ? jdef : env->NewStringUTF("");
            }
            env->ReleaseStringUTFChars(jkey, key);
        }
    }
    if (orig_native_get != nullptr) {
        return orig_native_get(env, clazz, jkey, jdef);
    }
    return jdef != nullptr ? jdef : env->NewStringUTF("");
}

static jint hooked_native_get_int(JNIEnv *env, jclass clazz, jstring jkey, jint def) {
    if (jkey != nullptr) {
        const char *key = env->GetStringUTFChars(jkey, nullptr);
        if (key != nullptr) {
            if (is_mslg_prop(key)) {
                char val[256];
                if (get_prop_from_daemon(key, val, sizeof(val)) && val[0] != '\0') {
                    env->ReleaseStringUTFChars(jkey, key);
                    return static_cast<jint>(strtol(val, nullptr, 0));
                }
                env->ReleaseStringUTFChars(jkey, key);
                return def;
            }
            env->ReleaseStringUTFChars(jkey, key);
        }
    }
    return orig_native_get_int ? orig_native_get_int(env, clazz, jkey, def) : def;
}

static jboolean hooked_native_get_bool(JNIEnv *env, jclass clazz, jstring jkey, jboolean def) {
    if (jkey != nullptr) {
        const char *key = env->GetStringUTFChars(jkey, nullptr);
        if (key != nullptr) {
            if (is_mslg_prop(key)) {
                char val[256];
                if (get_prop_from_daemon(key, val, sizeof(val)) && val[0] != '\0') {
                    env->ReleaseStringUTFChars(jkey, key);
                    if (strcmp(val, "1") == 0 || strcmp(val, "true") == 0 || strcmp(val, "y") == 0) return JNI_TRUE;
                    if (strcmp(val, "0") == 0 || strcmp(val, "false") == 0 || strcmp(val, "n") == 0) return JNI_FALSE;
                }
                env->ReleaseStringUTFChars(jkey, key);
                return def;
            }
            env->ReleaseStringUTFChars(jkey, key);
        }
    }
    return orig_native_get_bool ? orig_native_get_bool(env, clazz, jkey, def) : def;
}

class MuyuWpsModule : public zygisk::ModuleBase {
public:
    void onLoad(zygisk::Api *api, JNIEnv *env) override {
        this->api_ = api;
        this->env_ = env;
    }

    void preAppSpecialize(zygisk::AppSpecializeArgs *args) override {
        bool target = false;
        if (args->nice_name != nullptr) {
            const char *name = env_->GetStringUTFChars(args->nice_name, nullptr);
            if (name != nullptr) {
                if (strncmp(name, "com.xiaomi.mslgrdp", 18) == 0 ||
                    strncmp(name, "com.xiaomi.wpslauncher", 22) == 0) {
                    target = true;
                    LOGI("Matched target process: %s", name);
                }
                env_->ReleaseStringUTFChars(args->nice_name, name);
            }
        }
        if (!target) {
            api_->setOption(zygisk::DLCLOSE_MODULE_LIBRARY);
            return;
        }
        is_target_ = true;
    }

    void postAppSpecialize(const zygisk::AppSpecializeArgs * /*args*/) override {
        if (!is_target_) return;
        JNINativeMethod methods[] = {
            {"native_set", "(Ljava/lang/String;Ljava/lang/String;)V",
             reinterpret_cast<void *>(hooked_native_set)},
            {"native_get", "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
             reinterpret_cast<void *>(hooked_native_get)},
            {"native_get_int", "(Ljava/lang/String;I)I",
             reinterpret_cast<void *>(hooked_native_get_int)},
            {"native_get_boolean", "(Ljava/lang/String;Z)Z",
             reinterpret_cast<void *>(hooked_native_get_bool)},
        };
        api_->hookJniNativeMethods(env_, "android/os/SystemProperties", methods, 4);
        orig_native_set = reinterpret_cast<void (*)(JNIEnv *, jclass, jstring, jstring)>(methods[0].fnPtr);
        orig_native_get = reinterpret_cast<jstring (*)(JNIEnv *, jclass, jstring, jstring)>(methods[1].fnPtr);
        orig_native_get_int = reinterpret_cast<jint (*)(JNIEnv *, jclass, jstring, jint)>(methods[2].fnPtr);
        orig_native_get_bool = reinterpret_cast<jboolean (*)(JNIEnv *, jclass, jstring, jboolean)>(methods[3].fnPtr);
        LOGI("Hooked SystemProperties native_{set,get,get_int,get_boolean} (%p,%p,%p,%p)",
             (void *)orig_native_set, (void *)orig_native_get, (void *)orig_native_get_int, (void *)orig_native_get_bool);

        JNINativeMethod fsMethods[] = {
            {"list0", "(Ljava/io/File;)[Ljava/lang/String;",
             reinterpret_cast<void *>(hooked_unix_list0)},
        };
        api_->hookJniNativeMethods(env_, "java/io/UnixFileSystem", fsMethods, 1);
        orig_unix_list0 = reinterpret_cast<jobjectArray (*)(JNIEnv *, jobject, jobject)>(fsMethods[0].fnPtr);
        LOGI("Hooked UnixFileSystem.list0 (%p) for Android 17 scoped-storage NPE guard",
             (void *)orig_unix_list0);
    }

    void preServerSpecialize(zygisk::ServerSpecializeArgs * /*args*/) override {
        api_->setOption(zygisk::DLCLOSE_MODULE_LIBRARY);
    }

private:
    zygisk::Api *api_ = nullptr;
    JNIEnv *env_ = nullptr;
    bool is_target_ = false;
};

REGISTER_ZYGISK_MODULE(MuyuWpsModule)
