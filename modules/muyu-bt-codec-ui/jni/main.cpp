#include <android/log.h>
#include <jni.h>
#include <pthread.h>
#include <stdint.h>
#include <string.h>
#include <unistd.h>

#include "dex_payload.h"
#include "zygisk.hpp"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  "MuyuBtCodecUI", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "MuyuBtCodecUI", __VA_ARGS__)

namespace {

static void logAndClearException(JNIEnv *env, const char *step) {
    if (!env->ExceptionCheck()) return;
    jthrowable ex = env->ExceptionOccurred();
    env->ExceptionClear();
    if (ex) {
        jclass tc = env->FindClass("java/lang/Throwable");
        jmethodID toStr = tc ? env->GetMethodID(tc, "toString", "()Ljava/lang/String;") : nullptr;
        if (toStr) {
            jstring s = (jstring) env->CallObjectMethod(ex, toStr);
            if (s) {
                const char *cs = env->GetStringUTFChars(s, nullptr);
                LOGE("JNI exception at %s: %s", step, cs ? cs : "<null>");
                if (cs) env->ReleaseStringUTFChars(s, cs);
                env->DeleteLocalRef(s);
            }
            env->ExceptionClear();
        }
        if (tc) env->DeleteLocalRef(tc);
        env->DeleteLocalRef(ex);
    } else {
        LOGE("JNI exception at %s", step);
    }
}

static void *injectWorker(void *arg) {
    JavaVM *vm = reinterpret_cast<JavaVM *>(arg);
    if (!vm) return nullptr;

    JNIEnv *env = nullptr;
    if (vm->AttachCurrentThread(&env, nullptr) != JNI_OK || !env) {
        LOGE("AttachCurrentThread failed");
        return nullptr;
    }

    jclass atClass = env->FindClass("android/app/ActivityThread");
    if (!atClass || env->ExceptionCheck()) {
        logAndClearException(env, "FindClass ActivityThread");
        vm->DetachCurrentThread();
        return nullptr;
    }
    jmethodID curAppMid = env->GetStaticMethodID(
            atClass, "currentApplication", "()Landroid/app/Application;");
    if (!curAppMid || env->ExceptionCheck()) {
        logAndClearException(env, "GetStaticMethodID currentApplication");
        vm->DetachCurrentThread();
        return nullptr;
    }

    jobject app = nullptr;
    for (int i = 0; i < 120; ++i) {
        app = env->CallStaticObjectMethod(atClass, curAppMid);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            app = nullptr;
        }
        if (app != nullptr) break;
        usleep(150 * 1000);
    }

    if (!app) {
        LOGE("Timed out waiting for Application");
        vm->DetachCurrentThread();
        return nullptr;
    }

    jclass ctxClass = env->FindClass("android/content/Context");
    jmethodID getClMid = ctxClass
            ? env->GetMethodID(ctxClass, "getClassLoader", "()Ljava/lang/ClassLoader;")
            : nullptr;
    jobject appCl = (getClMid) ? env->CallObjectMethod(app, getClMid) : nullptr;
    if (!appCl || env->ExceptionCheck()) {
        logAndClearException(env, "getClassLoader");
        vm->DetachCurrentThread();
        return nullptr;
    }

    // Wrap embedded DEX bytes into a standard heap ByteBuffer
    jbyteArray dexArr = env->NewByteArray((jsize) kDexPayloadSize);
    if (!dexArr || env->ExceptionCheck()) {
        logAndClearException(env, "NewByteArray");
        vm->DetachCurrentThread();
        return nullptr;
    }
    env->SetByteArrayRegion(dexArr, 0, (jsize) kDexPayloadSize,
                            reinterpret_cast<const jbyte *>(kDexPayload));

    jclass bbClass = env->FindClass("java/nio/ByteBuffer");
    jmethodID wrapMid = bbClass
            ? env->GetStaticMethodID(bbClass, "wrap", "([B)Ljava/nio/ByteBuffer;")
            : nullptr;
    jobject dexBuf = wrapMid ? env->CallStaticObjectMethod(bbClass, wrapMid, dexArr) : nullptr;
    if (!dexBuf || env->ExceptionCheck()) {
        logAndClearException(env, "ByteBuffer.wrap");
        vm->DetachCurrentThread();
        return nullptr;
    }

    jclass imClClass = env->FindClass("dalvik/system/InMemoryDexClassLoader");
    jmethodID imCtor = imClClass
            ? env->GetMethodID(imClClass, "<init>",
                               "(Ljava/nio/ByteBuffer;Ljava/lang/ClassLoader;)V")
            : nullptr;
    jobject dexCl = imCtor ? env->NewObject(imClClass, imCtor, dexBuf, appCl) : nullptr;
    if (!dexCl || env->ExceptionCheck()) {
        logAndClearException(env, "new InMemoryDexClassLoader");
        vm->DetachCurrentThread();
        return nullptr;
    }

    jclass clClass = env->FindClass("java/lang/ClassLoader");
    jmethodID loadClassMid = clClass
            ? env->GetMethodID(clClass, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;")
            : nullptr;
    jstring entryName = env->NewStringUTF("com.muyu.btcodecui.ZygiskEntry");
    jclass entryClass = (loadClassMid && entryName)
            ? (jclass) env->CallObjectMethod(dexCl, loadClassMid, entryName)
            : nullptr;
    if (!entryClass || env->ExceptionCheck()) {
        logAndClearException(env, "loadClass ZygiskEntry");
        vm->DetachCurrentThread();
        return nullptr;
    }

    jmethodID installMid = env->GetStaticMethodID(
            entryClass, "install", "(Landroid/app/Application;)V");
    if (!installMid || env->ExceptionCheck()) {
        logAndClearException(env, "GetStaticMethodID install");
        vm->DetachCurrentThread();
        return nullptr;
    }

    env->CallStaticVoidMethod(entryClass, installMid, app);
    if (env->ExceptionCheck()) {
        logAndClearException(env, "ZygiskEntry.install");
    } else {
        LOGI("Injected com.muyu.btcodecui.ZygiskEntry into com.android.settings");
    }

    vm->DetachCurrentThread();
    return nullptr;
}

class BtCodecUiModule : public zygisk::ModuleBase {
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
            if (strcmp(name, "com.android.settings") == 0) {
                is_target = true;
            }
            env->ReleaseStringUTFChars(args->nice_name, name);
        }
        if (!is_target) {
            api->setOption(zygisk::DLCLOSE_MODULE_LIBRARY);
        }
    }

    void postAppSpecialize(const zygisk::AppSpecializeArgs *) override {
        if (!is_target) return;
        JavaVM *vm = nullptr;
        if (env->GetJavaVM(&vm) == JNI_OK && vm != nullptr) {
            pthread_t tid;
            if (pthread_create(&tid, nullptr, injectWorker, vm) == 0) {
                pthread_detach(tid);
            } else {
                LOGE("pthread_create failed");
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

REGISTER_ZYGISK_MODULE(BtCodecUiModule)
