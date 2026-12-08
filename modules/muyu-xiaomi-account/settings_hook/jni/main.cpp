#include <android/log.h>
#include <jni.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include "dex_payload.h"
#include "zygisk.hpp"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  "MuyuXiaomiAccountUI", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "MuyuXiaomiAccountUI", __VA_ARGS__)

namespace {

static void clearEx(JNIEnv *env, const char *step) {
    if (!env->ExceptionCheck()) return;
    env->ExceptionClear();
    LOGE("JNI exception at %s", step);
}

static void *injectWorker(void *arg) {
    JavaVM *vm = reinterpret_cast<JavaVM *>(arg);
    if (!vm) return nullptr;
    JNIEnv *env = nullptr;
    if (vm->AttachCurrentThread(&env, nullptr) != JNI_OK || !env) return nullptr;

    jclass atClass = env->FindClass("android/app/ActivityThread");
    jmethodID curAppMid = atClass ? env->GetStaticMethodID(atClass, "currentApplication", "()Landroid/app/Application;") : nullptr;
    if (!curAppMid || env->ExceptionCheck()) { clearEx(env, "ActivityThread"); vm->DetachCurrentThread(); return nullptr; }

    jobject app = nullptr;
    for (int i = 0; i < 120; ++i) {
        app = env->CallStaticObjectMethod(atClass, curAppMid);
        if (env->ExceptionCheck()) { env->ExceptionClear(); app = nullptr; }
        if (app != nullptr) break;
        usleep(150 * 1000);
    }
    if (!app) { vm->DetachCurrentThread(); return nullptr; }

    jclass ctxClass = env->FindClass("android/content/Context");
    jmethodID getClMid = ctxClass ? env->GetMethodID(ctxClass, "getClassLoader", "()Ljava/lang/ClassLoader;") : nullptr;
    jobject appCl = getClMid ? env->CallObjectMethod(app, getClMid) : nullptr;
    if (!appCl || env->ExceptionCheck()) { clearEx(env, "getClassLoader"); vm->DetachCurrentThread(); return nullptr; }

    jbyteArray dexArr = env->NewByteArray((jsize)kDexPayloadSize);
    env->SetByteArrayRegion(dexArr, 0, (jsize)kDexPayloadSize, reinterpret_cast<const jbyte *>(kDexPayload));

    jclass bbClass = env->FindClass("java/nio/ByteBuffer");
    jmethodID wrapMid = bbClass ? env->GetStaticMethodID(bbClass, "wrap", "([B)Ljava/nio/ByteBuffer;") : nullptr;
    jobject bb = wrapMid ? env->CallStaticObjectMethod(bbClass, wrapMid, dexArr) : nullptr;

    jclass dexClClass = env->FindClass("dalvik/system/InMemoryDexClassLoader");
    jmethodID dexCtor = dexClClass ? env->GetMethodID(dexClClass, "<init>", "(Ljava/nio/ByteBuffer;Ljava/lang/ClassLoader;)V") : nullptr;
    jobject dexCl = (dexCtor && bb) ? env->NewObject(dexClClass, dexCtor, bb, appCl) : nullptr;
    if (!dexCl || env->ExceptionCheck()) { clearEx(env, "InMemoryDexClassLoader"); vm->DetachCurrentThread(); return nullptr; }

    jclass clClass = env->FindClass("java/lang/ClassLoader");
    jmethodID loadMid = clClass ? env->GetMethodID(clClass, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;") : nullptr;
    jstring clsName = env->NewStringUTF("com.muyu.xiaomiaccount.settings.XiaomiAccountSettingsHook");
    jclass hookCls = (loadMid && clsName) ? (jclass)env->CallObjectMethod(dexCl, loadMid, clsName) : nullptr;
    if (!hookCls || env->ExceptionCheck()) { clearEx(env, "loadClass"); vm->DetachCurrentThread(); return nullptr; }

    jmethodID instMid = env->GetStaticMethodID(hookCls, "install", "(Landroid/app/Application;)V");
    if (instMid) {
        env->CallStaticVoidMethod(hookCls, instMid, app);
        if (env->ExceptionCheck()) clearEx(env, "install");
        else LOGI("Injected XiaomiAccountSettingsHook into com.android.settings");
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
        is_target = false;
        if (!args || !args->nice_name) {
            api->setOption(zygisk::DLCLOSE_MODULE_LIBRARY);
            return;
        }
        const char *name = env->GetStringUTFChars(args->nice_name, nullptr);
        if (name) {
            if (strcmp(name, "com.android.settings") == 0) is_target = true;
            env->ReleaseStringUTFChars(args->nice_name, name);
        }
        if (!is_target) api->setOption(zygisk::DLCLOSE_MODULE_LIBRARY);
    }

    void postAppSpecialize(const zygisk::AppSpecializeArgs *) override {
        if (!is_target) return;
        JavaVM *vm = nullptr;
        if (env->GetJavaVM(&vm) == JNI_OK && vm != nullptr) {
            pthread_t tid;
            if (pthread_create(&tid, nullptr, injectWorker, vm) == 0) {
                pthread_detach(tid);
            }
        }
    }

    void preServerSpecialize(zygisk::ServerSpecializeArgs *) override {
        api->setOption(zygisk::DLCLOSE_MODULE_LIBRARY);
    }

private:
    zygisk::Api *api = nullptr;
    JNIEnv *env = nullptr;
    bool is_target = false;
};

} // namespace

REGISTER_ZYGISK_MODULE(XiaomiAccountSettingsModule)
