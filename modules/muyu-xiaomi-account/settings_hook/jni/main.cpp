#include <android/log.h>
#include <jni.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include "compat_dex_payload.h"
#include "dex_payload.h"
#include "zygisk.hpp"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  "MuyuXiaomiAccountUI", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "MuyuXiaomiAccountUI", __VA_ARGS__)

namespace {

enum TargetMode {
    TARGET_NONE = 0,
    TARGET_SETTINGS = 1,
    TARGET_XIAOMI_ACCOUNT = 2,
};

struct WorkerArgs {
    JavaVM *vm;
    int mode;
};

static void clearEx(JNIEnv *env, const char *step) {
    if (!env->ExceptionCheck()) return;
    env->ExceptionClear();
    LOGE("JNI exception at %s", step);
}

static jobject waitForApplication(JNIEnv *env, int maxTries, int sleepUs) {
    jclass atClass = env->FindClass("android/app/ActivityThread");
    jmethodID curAppMid = atClass
            ? env->GetStaticMethodID(atClass, "currentApplication", "()Landroid/app/Application;")
            : nullptr;
    if (!curAppMid || env->ExceptionCheck()) {
        clearEx(env, "ActivityThread");
        return nullptr;
    }
    jobject app = nullptr;
    for (int i = 0; i < maxTries; ++i) {
        app = env->CallStaticObjectMethod(atClass, curAppMid);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            app = nullptr;
        }
        if (app != nullptr) return app;
        usleep(sleepUs);
    }
    return nullptr;
}

static jobject makeInMemoryCl(JNIEnv *env, const unsigned char *buf, size_t len, jobject parentCl) {
    jbyteArray dexArr = env->NewByteArray((jsize)len);
    if (!dexArr) return nullptr;
    env->SetByteArrayRegion(dexArr, 0, (jsize)len, reinterpret_cast<const jbyte *>(buf));

    jclass bbClass = env->FindClass("java/nio/ByteBuffer");
    jmethodID wrapMid = bbClass ? env->GetStaticMethodID(bbClass, "wrap", "([B)Ljava/nio/ByteBuffer;") : nullptr;
    jobject bb = wrapMid ? env->CallStaticObjectMethod(bbClass, wrapMid, dexArr) : nullptr;

    jclass dexClClass = env->FindClass("dalvik/system/InMemoryDexClassLoader");
    jmethodID dexCtor = dexClClass
            ? env->GetMethodID(dexClClass, "<init>", "(Ljava/nio/ByteBuffer;Ljava/lang/ClassLoader;)V")
            : nullptr;
    jobject dexCl = (dexCtor && bb) ? env->NewObject(dexClClass, dexCtor, bb, parentCl) : nullptr;
    if (!dexCl || env->ExceptionCheck()) {
        clearEx(env, "InMemoryDexClassLoader");
        return nullptr;
    }
    return dexCl;
}

static void injectSettingsHook(JNIEnv *env) {
    jobject app = waitForApplication(env, 120, 150 * 1000);
    if (!app) return;

    jclass ctxClass = env->FindClass("android/content/Context");
    jmethodID getClMid = ctxClass ? env->GetMethodID(ctxClass, "getClassLoader", "()Ljava/lang/ClassLoader;") : nullptr;
    jobject appCl = getClMid ? env->CallObjectMethod(app, getClMid) : nullptr;
    if (!appCl || env->ExceptionCheck()) { clearEx(env, "getClassLoader"); return; }

    jobject dexCl = makeInMemoryCl(env, kDexPayload, kDexPayloadSize, appCl);
    if (!dexCl) return;

    jclass clClass = env->FindClass("java/lang/ClassLoader");
    jmethodID loadMid = clClass ? env->GetMethodID(clClass, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;") : nullptr;
    jstring clsName = env->NewStringUTF("com.muyu.xiaomiaccount.settings.XiaomiAccountSettingsHook");
    jclass hookCls = (loadMid && clsName) ? (jclass)env->CallObjectMethod(dexCl, loadMid, clsName) : nullptr;
    if (!hookCls || env->ExceptionCheck()) { clearEx(env, "loadClass"); return; }

    jmethodID instMid = env->GetStaticMethodID(hookCls, "install", "(Landroid/app/Application;)V");
    if (instMid) {
        env->CallStaticVoidMethod(hookCls, instMid, app);
        if (env->ExceptionCheck()) clearEx(env, "install");
        else LOGI("Injected XiaomiAccountSettingsHook into com.android.settings");
    }
}

static void injectAccountCompat(JNIEnv *env) {
    // Poll fast (10 ms) so compat DEX is prepended BEFORE BaseActivity starts any auth/risk intent
    jobject app = waitForApplication(env, 400, 10 * 1000);
    if (!app) return;

    jclass ctxClass = env->FindClass("android/content/Context");
    jmethodID getClMid = ctxClass ? env->GetMethodID(ctxClass, "getClassLoader", "()Ljava/lang/ClassLoader;") : nullptr;
    jobject appCl = getClMid ? env->CallObjectMethod(app, getClMid) : nullptr;
    if (!appCl || env->ExceptionCheck()) { clearEx(env, "acc.getClassLoader"); return; }

    // Create standalone InMemoryDexClassLoader holding MiuiIntent / MiuiSettings / android.provider.MiuiSettings
    jclass clClass = env->FindClass("java/lang/ClassLoader");
    jmethodID getParentMid = clClass ? env->GetMethodID(clClass, "getParent", "()Ljava/lang/ClassLoader;") : nullptr;
    jobject parentCl = getParentMid ? env->CallObjectMethod(appCl, getParentMid) : nullptr;
    if (env->ExceptionCheck()) { env->ExceptionClear(); parentCl = nullptr; }

    jobject compatCl = makeInMemoryCl(env, kCompatDexPayload, kCompatDexPayloadSize, parentCl);
    if (!compatCl) return;

    // Prepend compatCl.pathList.dexElements to appCl.pathList.dexElements[0]
    jclass baseDexCl = env->FindClass("dalvik/system/BaseDexClassLoader");
    if (!baseDexCl || !env->IsInstanceOf(appCl, baseDexCl)) {
        clearEx(env, "acc.BaseDexClassLoader");
        return;
    }
    jfieldID pathListFid = env->GetFieldID(baseDexCl, "pathList", "Ldalvik/system/DexPathList;");
    if (!pathListFid || env->ExceptionCheck()) { clearEx(env, "acc.pathListFid"); return; }

    jobject appPathList = env->GetObjectField(appCl, pathListFid);
    jobject compatPathList = env->GetObjectField(compatCl, pathListFid);
    if (!appPathList || !compatPathList || env->ExceptionCheck()) { clearEx(env, "acc.getPathList"); return; }

    jclass dplClass = env->FindClass("dalvik/system/DexPathList");
    jfieldID elemsFid = dplClass ? env->GetFieldID(dplClass, "dexElements", "[Ldalvik/system/DexPathList$Element;") : nullptr;
    if (!elemsFid || env->ExceptionCheck()) { clearEx(env, "acc.dexElementsFid"); return; }

    jobjectArray appElems = (jobjectArray)env->GetObjectField(appPathList, elemsFid);
    jobjectArray compatElems = (jobjectArray)env->GetObjectField(compatPathList, elemsFid);
    if (!appElems || !compatElems || env->ExceptionCheck()) { clearEx(env, "acc.getElems"); return; }

    jsize appLen = env->GetArrayLength(appElems);
    jsize compatLen = env->GetArrayLength(compatElems);
    jclass elemClass = env->FindClass("dalvik/system/DexPathList$Element");
    if (!elemClass || env->ExceptionCheck()) { clearEx(env, "acc.elemClass"); return; }

    jobjectArray merged = env->NewObjectArray(compatLen + appLen, elemClass, nullptr);
    if (!merged || env->ExceptionCheck()) { clearEx(env, "acc.NewObjectArray"); return; }

    for (jsize i = 0; i < compatLen; ++i) {
        env->SetObjectArrayElement(merged, i, env->GetObjectArrayElement(compatElems, i));
    }
    for (jsize i = 0; i < appLen; ++i) {
        env->SetObjectArrayElement(merged, compatLen + i, env->GetObjectArrayElement(appElems, i));
    }
    env->SetObjectField(appPathList, elemsFid, merged);
    if (env->ExceptionCheck()) {
        clearEx(env, "acc.SetObjectField");
        return;
    }

    LOGI("Prepended MiuiIntent/MiuiSettings compat DEX (%d elems -> total %d) into com.xiaomi.account",
         (int)compatLen, (int)(compatLen + appLen));
}

static void *injectWorker(void *arg) {
    WorkerArgs *wa = reinterpret_cast<WorkerArgs *>(arg);
    if (!wa) return nullptr;
    JavaVM *vm = wa->vm;
    int mode = wa->mode;
    free(wa);
    if (!vm) return nullptr;

    JNIEnv *env = nullptr;
    if (vm->AttachCurrentThread(&env, nullptr) != JNI_OK || !env) return nullptr;

    if (mode == TARGET_SETTINGS) {
        injectSettingsHook(env);
    } else if (mode == TARGET_XIAOMI_ACCOUNT) {
        injectAccountCompat(env);
    }

    vm->DetachCurrentThread();
    return nullptr;
}

class XiaomiAccountSettingsModule : public zygisk::ModuleBase {
public:
    void onLoad(zygisk::Api *api, JNIEnv *env) override {
        this->api = api;
        this->env = env;
    }

    void preAppSpecialize(zygisk::AppSpecializeArgs *args) override {
        target_mode = TARGET_NONE;
        if (!args || !args->nice_name) {
            api->setOption(zygisk::DLCLOSE_MODULE_LIBRARY);
            return;
        }
        const char *name = env->GetStringUTFChars(args->nice_name, nullptr);
        if (name) {
            if (strcmp(name, "com.android.settings") == 0) {
                target_mode = TARGET_SETTINGS;
            } else if (strcmp(name, "com.xiaomi.account") == 0 ||
                       strncmp(name, "com.xiaomi.account:", 19) == 0) {
                target_mode = TARGET_XIAOMI_ACCOUNT;
            }
            env->ReleaseStringUTFChars(args->nice_name, name);
        }
        if (target_mode == TARGET_NONE) {
            api->setOption(zygisk::DLCLOSE_MODULE_LIBRARY);
        }
    }

    void postAppSpecialize(const zygisk::AppSpecializeArgs *) override {
        if (target_mode == TARGET_NONE) return;
        JavaVM *vm = nullptr;
        if (env->GetJavaVM(&vm) == JNI_OK && vm != nullptr) {
            WorkerArgs *wa = reinterpret_cast<WorkerArgs *>(malloc(sizeof(WorkerArgs)));
            if (wa) {
                wa->vm = vm;
                wa->mode = target_mode;
                pthread_t tid;
                if (pthread_create(&tid, nullptr, injectWorker, wa) == 0) {
                    pthread_detach(tid);
                } else {
                    free(wa);
                }
            }
        }
    }

    void preServerSpecialize(zygisk::ServerSpecializeArgs *) override {
        api->setOption(zygisk::DLCLOSE_MODULE_LIBRARY);
    }

private:
    zygisk::Api *api = nullptr;
    JNIEnv *env = nullptr;
    int target_mode = TARGET_NONE;
};

} // namespace

REGISTER_ZYGISK_MODULE(XiaomiAccountSettingsModule)
