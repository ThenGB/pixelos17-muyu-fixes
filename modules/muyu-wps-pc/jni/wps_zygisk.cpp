#include <android/log.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <link.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/un.h>
#include <unistd.h>

#include <atomic>

#include <mw_helper_dex.h>
#include "zygisk.hpp"

#define LOG_TAG "MuyuWpsZygisk"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

static const char *kPropCtlSock = "/dev/msl/rdp/.propctl";

static bool propctl_rpc(const char *req, char *out_buf, size_t out_sz);

static bool g_is_wps_launcher = false;
static bool g_is_mslg_rdp = false;
static bool g_is_systemui = false;
static bool g_is_nexus_launcher = false;

static void (*orig_native_set)(JNIEnv *, jclass, jstring, jstring) = nullptr;
static jstring (*orig_native_get)(JNIEnv *, jclass, jstring, jstring) = nullptr;
static jint (*orig_native_get_int)(JNIEnv *, jclass, jstring, jint) = nullptr;
static jboolean (*orig_native_get_bool)(JNIEnv *, jclass, jstring, jboolean) = nullptr;
static jobjectArray (*orig_unix_list0)(JNIEnv *, jobject, jobject) = nullptr;
static jstring (*orig_runtime_native_load)(JNIEnv *, jclass, jstring, jobject, jclass) = nullptr;

// ============================================================================
// Part 1: WpsLauncher Android 17 Multi-Window helper loader (InMemoryDex)
// ============================================================================

static std::atomic<bool> g_mw_helper_installed{false};
static pthread_mutex_t g_mw_helper_mtx = PTHREAD_MUTEX_INITIALIZER;

static void try_install_mw_helper(JNIEnv *env) {
    if (!g_is_wps_launcher || g_mw_helper_installed.load(std::memory_order_acquire)) {
        return;
    }
    if (env == nullptr || env->ExceptionCheck()) {
        return;
    }
    if (pthread_mutex_trylock(&g_mw_helper_mtx) != 0) {
        return;
    }
    if (g_mw_helper_installed.load(std::memory_order_relaxed)) {
        pthread_mutex_unlock(&g_mw_helper_mtx);
        return;
    }

    jclass atCls = env->FindClass("android/app/ActivityThread");
    jmethodID curAppMid = atCls ? env->GetStaticMethodID(atCls, "currentApplication", "()Landroid/app/Application;") : nullptr;
    jobject app = curAppMid ? env->CallStaticObjectMethod(atCls, curAppMid) : nullptr;
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        app = nullptr;
    }
    if (app == nullptr) {
        if (atCls) env->DeleteLocalRef(atCls);
        pthread_mutex_unlock(&g_mw_helper_mtx);
        return;
    }

    jclass objCls = env->GetObjectClass(app);
    jmethodID getClMid = objCls ? env->GetMethodID(objCls, "getClassLoader", "()Ljava/lang/ClassLoader;") : nullptr;
    jobject parentCl = getClMid ? env->CallObjectMethod(app, getClMid) : nullptr;

    jobject dexBuf = env->NewDirectByteBuffer(const_cast<uint8_t *>(kMwHelperDex), sizeof(kMwHelperDex));
    jclass imdclCls = env->FindClass("dalvik/system/InMemoryDexClassLoader");
    jmethodID imdclCtor = imdclCls ? env->GetMethodID(imdclCls, "<init>", "(Ljava/nio/ByteBuffer;Ljava/lang/ClassLoader;)V") : nullptr;
    jobject loader = (imdclCtor && dexBuf && parentCl)
                         ? env->NewObject(imdclCls, imdclCtor, dexBuf, parentCl)
                         : nullptr;

    jmethodID loadClsMid = imdclCls ? env->GetMethodID(imdclCls, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;") : nullptr;
    jstring helperName = loader ? env->NewStringUTF("com.muyu.wps.MuyuWpsMwHelper") : nullptr;
    jclass helperCls = (loadClsMid && helperName)
                           ? reinterpret_cast<jclass>(env->CallObjectMethod(loader, loadClsMid, helperName))
                           : nullptr;

    jmethodID installMid = helperCls ? env->GetStaticMethodID(helperCls, "install", "()Z") : nullptr;
    jboolean ok = installMid ? env->CallStaticBooleanMethod(helperCls, installMid) : JNI_FALSE;

    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        ok = JNI_FALSE;
    }

    if (ok == JNI_TRUE) {
        g_mw_helper_installed.store(true, std::memory_order_release);
        LOGI("Loaded and installed MuyuWpsMwHelper inside com.xiaomi.wpslauncher");
    }

    if (helperCls) env->DeleteLocalRef(helperCls);
    if (helperName) env->DeleteLocalRef(helperName);
    if (loader) env->DeleteLocalRef(loader);
    if (imdclCls) env->DeleteLocalRef(imdclCls);
    if (dexBuf) env->DeleteLocalRef(dexBuf);
    if (parentCl) env->DeleteLocalRef(parentCl);
    if (objCls) env->DeleteLocalRef(objCls);
    if (app) env->DeleteLocalRef(app);
    if (atCls) env->DeleteLocalRef(atCls);

    pthread_mutex_unlock(&g_mw_helper_mtx);
}

static std::atomic<bool> g_sysui_helper_installed{false};
static pthread_mutex_t g_sysui_helper_mtx = PTHREAD_MUTEX_INITIALIZER;

static void try_install_sysui_helper(JNIEnv *env) {
    if (!g_is_systemui || g_sysui_helper_installed.load(std::memory_order_acquire)) {
        return;
    }
    if (env == nullptr || env->ExceptionCheck()) {
        return;
    }
    if (pthread_mutex_trylock(&g_sysui_helper_mtx) != 0) {
        return;
    }
    if (g_sysui_helper_installed.load(std::memory_order_relaxed)) {
        pthread_mutex_unlock(&g_sysui_helper_mtx);
        return;
    }

    jclass atCls = env->FindClass("android/app/ActivityThread");
    jmethodID curAppMid = atCls ? env->GetStaticMethodID(atCls, "currentApplication", "()Landroid/app/Application;") : nullptr;
    jobject app = curAppMid ? env->CallStaticObjectMethod(atCls, curAppMid) : nullptr;
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        app = nullptr;
    }
    if (app == nullptr) {
        if (atCls) env->DeleteLocalRef(atCls);
        pthread_mutex_unlock(&g_sysui_helper_mtx);
        return;
    }

    jclass objCls = env->GetObjectClass(app);
    jmethodID getClMid = objCls ? env->GetMethodID(objCls, "getClassLoader", "()Ljava/lang/ClassLoader;") : nullptr;
    jobject parentCl = getClMid ? env->CallObjectMethod(app, getClMid) : nullptr;

    jobject dexBuf = env->NewDirectByteBuffer(const_cast<uint8_t *>(kMwHelperDex), sizeof(kMwHelperDex));
    jclass imdclCls = env->FindClass("dalvik/system/InMemoryDexClassLoader");
    jmethodID imdclCtor = imdclCls ? env->GetMethodID(imdclCls, "<init>", "(Ljava/nio/ByteBuffer;Ljava/lang/ClassLoader;)V") : nullptr;
    jobject loader = (imdclCtor && dexBuf && parentCl)
                         ? env->NewObject(imdclCls, imdclCtor, dexBuf, parentCl)
                         : nullptr;

    jmethodID loadClsMid = imdclCls ? env->GetMethodID(imdclCls, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;") : nullptr;
    jstring helperName = loader ? env->NewStringUTF("com.muyu.wps.MuyuWpsSysUiHelper") : nullptr;
    jclass helperCls = (loadClsMid && helperName)
                           ? reinterpret_cast<jclass>(env->CallObjectMethod(loader, loadClsMid, helperName))
                           : nullptr;

    jmethodID installMid = helperCls ? env->GetStaticMethodID(helperCls, "install", "()Z") : nullptr;
    jboolean ok = installMid ? env->CallStaticBooleanMethod(helperCls, installMid) : JNI_FALSE;

    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        ok = JNI_FALSE;
    }

    if (ok == JNI_TRUE) {
        g_sysui_helper_installed.store(true, std::memory_order_release);
        LOGI("Loaded and installed MuyuWpsSysUiHelper inside com.android.systemui");
    }

    if (helperCls) env->DeleteLocalRef(helperCls);
    if (helperName) env->DeleteLocalRef(helperName);
    if (loader) env->DeleteLocalRef(loader);
    if (imdclCls) env->DeleteLocalRef(imdclCls);
    if (dexBuf) env->DeleteLocalRef(dexBuf);
    if (parentCl) env->DeleteLocalRef(parentCl);
    if (objCls) env->DeleteLocalRef(objCls);
    if (app) env->DeleteLocalRef(app);
    if (atCls) env->DeleteLocalRef(atCls);

    pthread_mutex_unlock(&g_sysui_helper_mtx);
}

static std::atomic<bool> g_launcher_helper_installed{false};
static pthread_mutex_t g_launcher_helper_mtx = PTHREAD_MUTEX_INITIALIZER;

static void try_install_launcher_helper(JNIEnv *env) {
    if (!g_is_nexus_launcher || g_launcher_helper_installed.load(std::memory_order_acquire)) {
        return;
    }
    if (env == nullptr || env->ExceptionCheck()) {
        return;
    }
    if (pthread_mutex_trylock(&g_launcher_helper_mtx) != 0) {
        return;
    }
    if (g_launcher_helper_installed.load(std::memory_order_relaxed)) {
        pthread_mutex_unlock(&g_launcher_helper_mtx);
        return;
    }
    jclass atCls = env->FindClass("android/app/ActivityThread");
    jmethodID curAppMid = atCls ? env->GetStaticMethodID(atCls, "currentApplication", "()Landroid/app/Application;") : nullptr;
    jobject app = curAppMid ? env->CallStaticObjectMethod(atCls, curAppMid) : nullptr;
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        app = nullptr;
    }
    if (app == nullptr) {
        if (atCls) env->DeleteLocalRef(atCls);
        pthread_mutex_unlock(&g_launcher_helper_mtx);
        return;
    }
    jclass objCls = env->GetObjectClass(app);
    jmethodID getClMid = objCls ? env->GetMethodID(objCls, "getClassLoader", "()Ljava/lang/ClassLoader;") : nullptr;
    jobject parentCl = getClMid ? env->CallObjectMethod(app, getClMid) : nullptr;
    jclass dexClCls = env->FindClass("dalvik/system/InMemoryDexClassLoader");
    jmethodID dexCtor = dexClCls ? env->GetMethodID(dexClCls, "<init>", "(Ljava/nio/ByteBuffer;Ljava/lang/ClassLoader;)V") : nullptr;
    jobject buf = env->NewDirectByteBuffer(const_cast<unsigned char *>(kMwHelperDex), sizeof(kMwHelperDex));
    jobject dexCl = (dexCtor && buf && parentCl) ? env->NewObject(dexClCls, dexCtor, buf, parentCl) : nullptr;
    jmethodID loadClassMid = dexClCls ? env->GetMethodID(dexClCls, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;") : nullptr;
    jstring clsName = env->NewStringUTF("com.muyu.wps.MuyuWpsLauncherHelper");
    jclass helperCls = (dexCl && loadClassMid && clsName)
            ? static_cast<jclass>(env->CallObjectMethod(dexCl, loadClassMid, clsName))
            : nullptr;
    jmethodID installMid = helperCls ? env->GetStaticMethodID(helperCls, "install", "()Z") : nullptr;
    jboolean ok = (helperCls && installMid) ? env->CallStaticBooleanMethod(helperCls, installMid) : JNI_FALSE;
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        ok = JNI_FALSE;
    }
    if (ok == JNI_TRUE) {
        g_launcher_helper_installed.store(true, std::memory_order_release);
        LOGI("Installed MuyuWpsLauncherHelper into NexusLauncher");
    }
    if (helperCls) env->DeleteLocalRef(helperCls);
    if (clsName) env->DeleteLocalRef(clsName);
    if (dexCl) env->DeleteLocalRef(dexCl);
    if (buf) env->DeleteLocalRef(buf);
    if (dexClCls) env->DeleteLocalRef(dexClCls);
    if (parentCl) env->DeleteLocalRef(parentCl);
    if (objCls) env->DeleteLocalRef(objCls);
    if (app) env->DeleteLocalRef(app);
    if (atCls) env->DeleteLocalRef(atCls);
    pthread_mutex_unlock(&g_launcher_helper_mtx);
}

// ============================================================================
// Part 2: MSLgRdp dynamic RAIL workArea & output-size hooks (libfreerdp-android)
// ============================================================================

using fn_parse_cmd_t = int (*)(void *settings, int argc, char **argv, int allowUnknown);
using fn_rail_init_t = int (*)(void *androidCtx, void *rail);
using fn_rail_uninit_t = void (*)(void *androidCtx, void *rail);
using fn_rail_handshake_t = uint32_t (*)(void *rail, void *order);
using fn_rail_client_sysparam_t = uint32_t (*)(void *rail, void *sysparam);

static fn_parse_cmd_t orig_parse_cmd = nullptr;
static fn_rail_init_t orig_rail_init = nullptr;
static fn_rail_uninit_t orig_rail_uninit = nullptr;
static fn_rail_handshake_t orig_rail_handshake = nullptr;
static fn_rail_handshake_t orig_rail_handshake_ex = nullptr;

static pthread_mutex_t g_rail_mtx = PTHREAD_MUTEX_INITIALIZER;
static void *g_active_rail = nullptr;
static bool g_rail_ready = false;
static bool g_snap_supported = false;
static int64_t g_rail_session = 0;
static int g_output_dim = 3200;
static int g_default_w = 3200;
static int g_default_h = 2000;
static int g_last_workarea_w = 0;
static int g_last_workarea_h = 0;
static std::atomic<bool> g_freerdp_hooked{false};
static std::atomic<bool> g_watcher_started{false};

static bool read_mw_size_from_daemon(int *out_w, int *out_h) {
    char resp[128];
    if (!propctl_rpc("GET sys.mslg.mw_size\n", resp, sizeof(resp))) return false;
    if (strncmp(resp, "VAL=", 4) != 0) return false;
    int w = 0, h = 0;
    if (sscanf(resp + 4, "%dx%d", &w, &h) == 2 && w >= 320 && h >= 240) {
        *out_w = w;
        *out_h = h;
        return true;
    }
    return false;
}

static void send_workarea_locked(void *rail, int w, int h, bool force) {
    if (rail == nullptr) return;
    if (w < 320) w = 320;
    if (h < 240) h = 240;
    if (w > g_output_dim) w = g_output_dim;
    if (h > g_output_dim) h = g_output_dim;
    w &= ~1;
    h &= ~1;

    if (!force && w == g_last_workarea_w && h == g_last_workarea_h) {
        return;
    }

    auto client_sysparam = *reinterpret_cast<fn_rail_client_sysparam_t *>(
        reinterpret_cast<char *>(rail) + 0x20);
    if (client_sysparam == nullptr) {
        LOGW("send_workarea_locked: rail->ClientSystemParam is null");
        return;
    }

    // RAIL_SYSPARAM_ORDER layout verified against both libfreerdp-client2.so
    // (rail_client_system_param copies 0x80 bytes) and Weston rdp-backend.so:
    //   +0x04: uint32_t params (0x10 = SPI_MASK_SET_WORK_AREA)
    //   +0x18: int16_t workArea.left   (0)
    //   +0x1a: int16_t workArea.top    (0)
    //   +0x1c: int16_t workArea.right  (w)
    //   +0x1e: int16_t workArea.bottom (h)
    alignas(16) uint8_t sysparam[0x80];
    memset(sysparam, 0, sizeof(sysparam));
    *reinterpret_cast<uint32_t *>(sysparam + 0x04) = 0x10u;
    *reinterpret_cast<int16_t *>(sysparam + 0x18) = 0;
    *reinterpret_cast<int16_t *>(sysparam + 0x1a) = 0;
    *reinterpret_cast<int16_t *>(sysparam + 0x1c) = static_cast<int16_t>(w);
    *reinterpret_cast<int16_t *>(sysparam + 0x1e) = static_cast<int16_t>(h);

    uint32_t rc = client_sysparam(rail, sysparam);
    if (rc == 0) {
        g_last_workarea_w = w;
        g_last_workarea_h = h;
    }
    LOGI("RAIL SPI_SETWORKAREA -> 0,0,%d,%d (output=%dx%d, rc=%u)",
         w, h, g_output_dim, g_output_dim, rc);
}

static void announce_rail_session(int64_t session) {
    char req[48], response[16];
    snprintf(req, sizeof(req), "RAIL %lld\n", static_cast<long long>(session));
    propctl_rpc(req, response, sizeof(response));
}

static int64_t supported_snap_session_locked() {
    return g_rail_ready && g_snap_supported ? g_rail_session : 0;
}

static uint32_t hooked_rail_handshake_common(void *rail, void *order,
                                           fn_rail_handshake_t orig_fn, bool extended) {
    uint32_t flags = 0;
    if (extended && order != nullptr) {
        // RAIL_HANDSHAKE_EX_ORDER contains buildNumber followed by handshakeFlags.
        memcpy(&flags, static_cast<const char *>(order) + 4, sizeof(flags));
    }
    uint32_t rc = orig_fn ? orig_fn(rail, order) : 0;
    if (rc == 0) {
        int w = g_default_w;
        int h = g_default_h;
        read_mw_size_from_daemon(&w, &h);
        int64_t session = 0;
        pthread_mutex_lock(&g_rail_mtx);
        if (g_active_rail == rail) {
            g_snap_supported |= (flags & 0x04u) != 0;
            g_rail_ready = true;
            session = supported_snap_session_locked();
            send_workarea_locked(rail, w, h, true);
        }
        pthread_mutex_unlock(&g_rail_mtx);
        if (session != 0) announce_rail_session(session);
    }
    return rc;
}

static uint32_t hooked_rail_handshake(void *rail, void *order) {
    return hooked_rail_handshake_common(rail, order, orig_rail_handshake, false);
}

static uint32_t hooked_rail_handshake_ex(void *rail, void *order) {
    return hooked_rail_handshake_common(rail, order, orig_rail_handshake_ex, true);
}

static int hooked_android_rail_init(void *androidCtx, void *rail) {
    int rc = orig_rail_init ? orig_rail_init(androidCtx, rail) : 0;
    if (rc != 0 && rail != nullptr) {
        pthread_mutex_lock(&g_rail_mtx);
        if (g_active_rail != rail) {
            g_active_rail = rail;
            g_rail_ready = false;
            g_snap_supported = false;
            // The OEM JNI returns context->instance as the Java session id.
            memcpy(&g_rail_session, androidCtx, sizeof(g_rail_session));
            g_last_workarea_w = 0;
            g_last_workarea_h = 0;
        }

        auto **hs_slot = reinterpret_cast<fn_rail_handshake_t *>(reinterpret_cast<char *>(rail) + 0x40);
        auto **hsex_slot = reinterpret_cast<fn_rail_handshake_t *>(reinterpret_cast<char *>(rail) + 0x48);
        if (*hs_slot != nullptr && *hs_slot != hooked_rail_handshake) {
            orig_rail_handshake = *hs_slot;
            *hs_slot = hooked_rail_handshake;
        }
        if (*hsex_slot != nullptr && *hsex_slot != hooked_rail_handshake_ex) {
            orig_rail_handshake_ex = *hsex_slot;
            *hsex_slot = hooked_rail_handshake_ex;
        }
        LOGI("Wrapped RailClientContext=%p handshakes for dynamic multi-window workArea", rail);
        pthread_mutex_unlock(&g_rail_mtx);
    }
    return rc;
}

static void hooked_android_rail_uninit(void *androidCtx, void *rail) {
    pthread_mutex_lock(&g_rail_mtx);
    const bool clear_session = g_active_rail == rail && supported_snap_session_locked() != 0;
    if (g_active_rail == rail) {
        g_active_rail = nullptr;
        g_rail_session = 0;
        g_rail_ready = false;
        g_snap_supported = false;
        g_last_workarea_w = 0;
        g_last_workarea_h = 0;
    }
    pthread_mutex_unlock(&g_rail_mtx);
    if (clear_session) announce_rail_session(0);
    if (orig_rail_uninit) {
        orig_rail_uninit(androidCtx, rail);
    }
}

static int hooked_parse_cmd(void *settings, int argc, char **argv, int allowUnknown) {
    if (!orig_parse_cmd || argc <= 0 || argv == nullptr) {
        return orig_parse_cmd ? orig_parse_cmd(settings, argc, argv, allowUnknown) : -1;
    }

    char **new_argv = reinterpret_cast<char **>(calloc(static_cast<size_t>(argc) + 2, sizeof(char *)));
    char size_arg[64] = {0};
    char scale_desktop_arg[32] = "/scale-desktop:175";
    char scale_arg[32] = "/scale:180";
    bool has_scale_desktop = false;
    if (!new_argv) {
        return orig_parse_cmd(settings, argc, argv, allowUnknown);
    }

    int new_argc = argc;
    for (int i = 0; i < argc; ++i) {
        new_argv[i] = argv[i];
        if (argv[i] != nullptr && strncmp(argv[i], "/size:", 6) == 0) {
            int w = 0, h = 0;
            if (sscanf(argv[i] + 6, "%dx%d", &w, &h) == 2 && w > 0 && h > 0) {
                int max_dim = (w > h) ? w : h;
                max_dim = (max_dim + 1) & ~1;
                if (max_dim < 3200) max_dim = 3200;
                g_output_dim = max_dim;
                g_default_w = w;
                g_default_h = h;
                snprintf(size_arg, sizeof(size_arg), "/size:%dx%d", max_dim, max_dim);
                new_argv[i] = size_arg;
                LOGI("Expanded Weston virtual output %s -> %s (covers landscape/portrait/multi-window)",
                     argv[i], size_arg);
            }
        } else if (argv[i] != nullptr && strncmp(argv[i], "/scale-desktop:", 15) == 0) {
            has_scale_desktop = true;
            int sc = atoi(argv[i] + 15);
            if (sc > 175) {
                new_argv[i] = scale_desktop_arg;
                LOGI("Optimized WPS PC desktop scale %s -> %s (prevents Home/Recent horizontal clipping)",
                     argv[i], scale_desktop_arg);
            }
        } else if (argv[i] != nullptr && strncmp(argv[i], "/scale:", 7) == 0) {
            int sc = atoi(argv[i] + 7);
            if (sc > 180) {
                new_argv[i] = scale_arg;
                LOGI("Optimized WPS PC scale %s -> %s", argv[i], scale_arg);
            }
        }
    }
    if (!has_scale_desktop) {
        new_argv[new_argc++] = scale_desktop_arg;
        LOGI("Injected WPS PC desktop scale %s (prevents 250%% Home/Recent clipping)", scale_desktop_arg);
    }

    int rc = orig_parse_cmd(settings, new_argc, new_argv, allowUnknown);
    free(new_argv);
    return rc;
}

static void apply_viewport_message(const char *line) {
    long long session;
    int window, width, height;
    char extra;
    if (sscanf(line, "CLOSE %20lld %9d %c", &session, &window, &extra) == 2) {
        if (session == 0 || window <= 0) return;
        pthread_mutex_lock(&g_rail_mtx);
        if (session == supported_snap_session_locked() && g_active_rail != nullptr) {
            struct SysCommandOrder {
                uint32_t window_id;
                uint16_t command;
                uint16_t pad;
            } sc = {static_cast<uint32_t>(window), 0xF060 /* SC_CLOSE */, 0};
            auto syscommand = *reinterpret_cast<uint32_t (**)(void *, const SysCommandOrder *)>(
                    static_cast<char *>(g_active_rail) + 0x30);
            if (syscommand != nullptr) {
                uint32_t rc = syscommand(g_active_rail, &sc);
                LOGI("RAIL SC_CLOSE for destroyed modal window %d (rc=%u)", window, rc);
            }
        }
        pthread_mutex_unlock(&g_rail_mtx);
        return;
    }
    if (sscanf(line, "WORKAREA %20lld %4d %4d %c", &session, &width, &height, &extra) == 3) {
        if (session == 0 || width < 320 || height < 240) return;
        pthread_mutex_lock(&g_rail_mtx);
        if (session == supported_snap_session_locked()) {
            send_workarea_locked(g_active_rail, width, height, false);
        }
        pthread_mutex_unlock(&g_rail_mtx);
    } else {
        int left = 0, top = 0;
        bool is_snap = false;
        bool need_restore = false;
        const char *snap_args = line;
        if (strncmp(line, "RESTORE_SNAP ", 13) == 0) {
            need_restore = true;
            snap_args = line + 13;
        } else if (strncmp(line, "SNAP ", 5) == 0) {
            snap_args = line + 5;
        }
        if (snap_args != line) {
            if (sscanf(snap_args, "%20lld %9d %4d %4d %4d %4d %c",
                       &session, &window, &left, &top, &width, &height, &extra) == 6) {
                is_snap = true;
            } else if (sscanf(snap_args, "%20lld %9d %4d %4d %c",
                              &session, &window, &width, &height, &extra) == 4) {
                left = 0;
                top = 0;
                is_snap = true;
            }
        }
        if (is_snap) {
            if (session == 0 || window <= 0 || width < 160 || height < 120) return;
            pthread_mutex_lock(&g_rail_mtx);
            if (session == supported_snap_session_locked() && width <= g_output_dim && height <= g_output_dim) {
                if (left < 0) left = 0;
                if (top < 0) top = 0;
                if (left + width > g_output_dim) left = g_output_dim - width;
                if (top + height > g_output_dim) top = g_output_dim - height;
                struct SnapOrder {
                    uint32_t window_id;
                    int16_t left, top, right, bottom;
                } order = {static_cast<uint32_t>(window),
                           static_cast<int16_t>(left),
                           static_cast<int16_t>(top),
                           static_cast<int16_t>(left + width),
                           static_cast<int16_t>(top + height)};
                static_assert(sizeof(SnapOrder) == 12);
                if (need_restore) {
                    struct SysCommandOrder {
                        uint32_t window_id;
                        uint16_t command;
                        uint16_t pad;
                    } sc = {static_cast<uint32_t>(window), 0xF120 /* SC_RESTORE */, 0};
                    static_assert(sizeof(SysCommandOrder) == 8);
                    auto syscommand = *reinterpret_cast<uint32_t (**)(void *, const SysCommandOrder *)>(
                            static_cast<char *>(g_active_rail) + 0x30);
                    if (syscommand != nullptr) {
                        uint32_t sc_rc = syscommand(g_active_rail, &sc);
                        LOGI("RAIL SC_RESTORE for maximized window %d (rc=%u)", window, sc_rc);
                    }
                }
                auto snap = *reinterpret_cast<uint32_t (**)(void *, const SnapOrder *)>(
                        static_cast<char *>(g_active_rail) + 0xd8);
                if (snap != nullptr) {
                    uint32_t rc = snap(g_active_rail, &order);
                    LOGI("RAIL viewport for window %d -> (%d,%d)+%dx%d (rc=%u)",
                         window, left, top, width, height, rc);
                }
            }
            pthread_mutex_unlock(&g_rail_mtx);
            return;
        }
        if (sscanf(line, "%4dx%4d%c", &width, &height, &extra) == 2 && width >= 320 && height >= 240) {
            pthread_mutex_lock(&g_rail_mtx);
            if (g_rail_ready) send_workarea_locked(g_active_rail, width, height, false);
            pthread_mutex_unlock(&g_rail_mtx);
        }
        return;
    }
}

static void *mw_size_watcher_thread(void * /*arg*/) {
    LOGI("Starting event-driven MW_SIZE subscriber over %s (0%% CPU idle)", kPropCtlSock);
    for (;;) {
        int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
        if (fd < 0) {
            usleep(500000);
            continue;
        }
        struct sockaddr_un addr;
        memset(&addr, 0, sizeof(addr));
        addr.sun_family = AF_UNIX;
        strncpy(addr.sun_path, kPropCtlSock, sizeof(addr.sun_path) - 1);
        if (connect(fd, reinterpret_cast<struct sockaddr *>(&addr), sizeof(addr)) < 0) {
            close(fd);
            usleep(500000);
            continue;
        }
        const char *sub = "SUB_RAIL\n";
        if (write(fd, sub, strlen(sub)) <= 0) {
            close(fd);
            usleep(500000);
            continue;
        }
        LOGI("Subscribed to RAIL viewport updates on %s", kPropCtlSock);
        pthread_mutex_lock(&g_rail_mtx);
        int64_t session = supported_snap_session_locked();
        pthread_mutex_unlock(&g_rail_mtx);
        if (session != 0) announce_rail_session(session);

        char line[128];
        size_t pos = 0;
        char chunk[128];
        for (;;) {
            ssize_t r = read(fd, chunk, sizeof(chunk));
            if (r <= 0) {
                if (r < 0 && errno == EINTR) continue;
                break;
            }
            for (ssize_t i = 0; i < r; ++i) {
                char c = chunk[i];
                if (c == '\n' || c == '\r') {
                    if (pos > 0) {
                        line[pos] = '\0';
                        apply_viewport_message(line);
                        pos = 0;
                    }
                } else if (pos + 1 < sizeof(line)) {
                    line[pos++] = c;
                }
            }
        }
        close(fd);
        usleep(300000);
    }
    return nullptr;
}

struct PltPatchTarget {
    const char *sym_name;
    void *replacement;
    void **original_out;
    bool patched;
};

struct ElfPatchCtx {
    PltPatchTarget *targets;
    size_t count;
    bool found_lib;
};

static bool patch_got_slot(void **slot, void *new_fn, void **old_out) {
    if (!slot || !new_fn) return false;
    long pagesz = sysconf(_SC_PAGESIZE);
    if (pagesz <= 0) pagesz = 4096;
    uintptr_t addr = reinterpret_cast<uintptr_t>(slot);
    uintptr_t page = addr & ~(static_cast<uintptr_t>(pagesz) - 1);
    if (mprotect(reinterpret_cast<void *>(page), static_cast<size_t>(pagesz), PROT_READ | PROT_WRITE) != 0) {
        LOGW("mprotect(RW) failed for GOT %p: %s", slot, strerror(errno));
        return false;
    }
    if (old_out) *old_out = *slot;
    *slot = new_fn;
    __builtin___clear_cache(reinterpret_cast<char *>(slot), reinterpret_cast<char *>(slot + 1));
    mprotect(reinterpret_cast<void *>(page), static_cast<size_t>(pagesz), PROT_READ);
    return true;
}

static int dl_phdr_cb(struct dl_phdr_info *info, size_t /*size*/, void *data) {
    auto *ctx = reinterpret_cast<ElfPatchCtx *>(data);
    if (!info->dlpi_name) return 0;
    const char *base = strrchr(info->dlpi_name, '/');
    const char *fname = base ? (base + 1) : info->dlpi_name;
    if (strcmp(fname, "libfreerdp-android.so") != 0) {
        return 0;
    }
    ctx->found_lib = true;

    const ElfW(Dyn) *dyn = nullptr;
    for (ElfW(Half) i = 0; i < info->dlpi_phnum; ++i) {
        if (info->dlpi_phdr[i].p_type == PT_DYNAMIC) {
            dyn = reinterpret_cast<const ElfW(Dyn) *>(info->dlpi_addr + info->dlpi_phdr[i].p_vaddr);
            break;
        }
    }
    if (!dyn) return 1;

    const ElfW(Sym) *symtab = nullptr;
    const char *strtab = nullptr;
    const ElfW(Rela) *jmprel = nullptr;
    size_t pltrelsz = 0;

    uintptr_t load_bias = static_cast<uintptr_t>(info->dlpi_addr);
    auto fix_ptr = [load_bias](ElfW(Addr) val) -> uintptr_t {
        return (val < load_bias) ? (load_bias + static_cast<uintptr_t>(val))
                                 : static_cast<uintptr_t>(val);
    };

    for (const ElfW(Dyn) *d = dyn; d->d_tag != DT_NULL; ++d) {
        switch (d->d_tag) {
            case DT_SYMTAB:
                symtab = reinterpret_cast<const ElfW(Sym) *>(fix_ptr(d->d_un.d_ptr));
                break;
            case DT_STRTAB:
                strtab = reinterpret_cast<const char *>(fix_ptr(d->d_un.d_ptr));
                break;
            case DT_JMPREL:
                jmprel = reinterpret_cast<const ElfW(Rela) *>(fix_ptr(d->d_un.d_ptr));
                break;
            case DT_PLTRELSZ:
                pltrelsz = static_cast<size_t>(d->d_un.d_val);
                break;
            default:
                break;
        }
    }

    if (!symtab || !strtab || !jmprel || pltrelsz == 0) {
        LOGW("libfreerdp-android.so missing DT_SYMTAB/STRTAB/JMPREL");
        return 1;
    }

    size_t nrel = pltrelsz / sizeof(ElfW(Rela));
    for (size_t i = 0; i < nrel; ++i) {
        ElfW(Xword) sym_idx = ELF64_R_SYM(jmprel[i].r_info);
        const char *name = strtab + symtab[sym_idx].st_name;
        for (size_t t = 0; t < ctx->count; ++t) {
            if (!ctx->targets[t].patched && strcmp(name, ctx->targets[t].sym_name) == 0) {
                auto **slot = reinterpret_cast<void **>(info->dlpi_addr + jmprel[i].r_offset);
                if (patch_got_slot(slot, ctx->targets[t].replacement, ctx->targets[t].original_out)) {
                    ctx->targets[t].patched = true;
                    LOGI("PLT-hooked %s in libfreerdp-android.so (orig=%p)", name, *ctx->targets[t].original_out);
                }
            }
        }
    }
    return 1;
}

static void install_freerdp_mw_hooks() {
    bool expected = false;
    if (!g_freerdp_hooked.compare_exchange_strong(expected, true)) {
        return;
    }

    PltPatchTarget targets[] = {
        {"freerdp_client_settings_parse_command_line",
         reinterpret_cast<void *>(hooked_parse_cmd),
         reinterpret_cast<void **>(&orig_parse_cmd), false},
        {"android_rail_init",
         reinterpret_cast<void *>(hooked_android_rail_init),
         reinterpret_cast<void **>(&orig_rail_init), false},
        {"android_rail_uninit",
         reinterpret_cast<void *>(hooked_android_rail_uninit),
         reinterpret_cast<void **>(&orig_rail_uninit), false},
    };
    ElfPatchCtx ctx{targets, 3, false};
    dl_iterate_phdr(dl_phdr_cb, &ctx);

    if (!ctx.found_lib) {
        g_freerdp_hooked.store(false);
        return;
    }

    bool w_exp = false;
    if (g_watcher_started.compare_exchange_strong(w_exp, true)) {
        pthread_t tid;
        pthread_attr_t attr;
        pthread_attr_init(&attr);
        pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
        pthread_create(&tid, &attr, mw_size_watcher_thread, nullptr);
        pthread_attr_destroy(&attr);
    }
}

static jstring hooked_runtime_native_load(JNIEnv *env, jclass cls, jstring jfilename,
                                          jobject jloader, jclass jcaller) {
    jstring err = orig_runtime_native_load
                      ? orig_runtime_native_load(env, cls, jfilename, jloader, jcaller)
                      : nullptr;
    if (err == nullptr && jfilename != nullptr && g_is_mslg_rdp &&
        !g_freerdp_hooked.load(std::memory_order_acquire)) {
        const char *fname = env->GetStringUTFChars(jfilename, nullptr);
        if (fname != nullptr) {
            bool is_freerdp = (strstr(fname, "libfreerdp-android.so") != nullptr);
            env->ReleaseStringUTFChars(jfilename, fname);
            if (is_freerdp) {
                install_freerdp_mw_hooks();
            }
        }
    }
    return err;
}

// ============================================================================
// Part 3: Existing Android 17 scoped-storage NPE guard & SystemProperties bridge
// ============================================================================

static jobjectArray hooked_unix_list0(JNIEnv *env, jobject thiz, jobject jfile) {
    jobjectArray res = orig_unix_list0 ? orig_unix_list0(env, thiz, jfile) : nullptr;
    if (res != nullptr || jfile == nullptr) {
        return res;
    }
    jclass fileCls = env->FindClass("java/io/File");
    if (!fileCls) return nullptr;
    jmethodID getPathMid = env->GetMethodID(fileCls, "getPath", "()Ljava/lang/String;");
    jmethodID isDirMid = env->GetMethodID(fileCls, "isDirectory", "()Z");
    env->DeleteLocalRef(fileCls);
    if (!getPathMid || !isDirMid) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }
    jboolean isDir = env->CallBooleanMethod(jfile, isDirMid);
    if (env->ExceptionCheck()) { env->ExceptionClear(); return nullptr; }
    if (!isDir) return nullptr;

    jstring jpath = (jstring)env->CallObjectMethod(jfile, getPathMid);
    if (env->ExceptionCheck() || !jpath) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        if (jpath) env->DeleteLocalRef(jpath);
        return nullptr;
    }
    const char *path = env->GetStringUTFChars(jpath, nullptr);
    bool isExtStorage = false;
    if (path != nullptr) {
        isExtStorage = (strncmp(path, "/storage/", 9) == 0 ||
                        strncmp(path, "/sdcard", 7) == 0 ||
                        strncmp(path, "/mnt/", 5) == 0);
        env->ReleaseStringUTFChars(jpath, path);
    }
    env->DeleteLocalRef(jpath);
    if (!isExtStorage) return nullptr;

    jclass strCls = env->FindClass("java/lang/String");
    if (!strCls) return nullptr;
    jobjectArray empty = env->NewObjectArray(0, strCls, nullptr);
    env->DeleteLocalRef(strCls);
    return empty;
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
        if (w < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (w == 0) break;
        sent += static_cast<size_t>(w);
    }

    ssize_t r = -1;
    do {
        r = read(fd, out_buf, out_sz - 1);
    } while (r < 0 && errno == EINTR);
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
    if (g_is_wps_launcher && !g_mw_helper_installed.load(std::memory_order_acquire)) {
        try_install_mw_helper(env);
    }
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
    if (g_is_wps_launcher && !g_mw_helper_installed.load(std::memory_order_acquire)) {
        try_install_mw_helper(env);
    } else if (g_is_systemui) {
        if (!g_sysui_helper_installed.load(std::memory_order_acquire)) {
            try_install_sysui_helper(env);
        }
        return orig_native_get ? orig_native_get(env, clazz, jkey, jdef)
                               : (jdef != nullptr ? jdef : env->NewStringUTF(""));
    } else if (g_is_nexus_launcher) {
        if (!g_launcher_helper_installed.load(std::memory_order_acquire)) {
            try_install_launcher_helper(env);
        }
        return orig_native_get ? orig_native_get(env, clazz, jkey, jdef)
                               : (jdef != nullptr ? jdef : env->NewStringUTF(""));
    }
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
    if (g_is_systemui) {
        if (!g_sysui_helper_installed.load(std::memory_order_acquire)) {
            try_install_sysui_helper(env);
        }
        return orig_native_get_bool ? orig_native_get_bool(env, clazz, jkey, def) : def;
    } else if (g_is_nexus_launcher) {
        if (!g_launcher_helper_installed.load(std::memory_order_acquire)) {
            try_install_launcher_helper(env);
        }
        return orig_native_get_bool ? orig_native_get_bool(env, clazz, jkey, def) : def;
    }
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
                if (strncmp(name, "com.xiaomi.mslgrdp", 18) == 0) {
                    target = true;
                    g_is_mslg_rdp = true;
                    LOGI("Matched MSLgRdp process: %s", name);
                } else if (strncmp(name, "com.xiaomi.wpslauncher", 22) == 0) {
                    target = true;
                    g_is_wps_launcher = true;
                    LOGI("Matched WpsLauncher process: %s", name);
                } else if (strcmp(name, "com.android.systemui") == 0) {
                    target = true;
                    g_is_systemui = true;
                    LOGI("Matched SystemUI process for WPS single-header policy");
                } else if (strcmp(name, "com.google.android.apps.nexuslauncher") == 0) {
                    target = true;
                    g_is_nexus_launcher = true;
                    LOGI("Matched NexusLauncher process for WPS Desktop Taskbar multi-instance");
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

        if (g_is_systemui || g_is_nexus_launcher) {
            JNINativeMethod sysuiMethods[] = {
                {"native_get", "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
                 reinterpret_cast<void *>(hooked_native_get)},
                {"native_get_boolean", "(Ljava/lang/String;Z)Z",
                 reinterpret_cast<void *>(hooked_native_get_bool)},
            };
            api_->hookJniNativeMethods(env_, "android/os/SystemProperties", sysuiMethods, 2);
            orig_native_get = reinterpret_cast<jstring (*)(JNIEnv *, jclass, jstring, jstring)>(sysuiMethods[0].fnPtr);
            orig_native_get_bool = reinterpret_cast<jboolean (*)(JNIEnv *, jclass, jstring, jboolean)>(sysuiMethods[1].fnPtr);
            return;
        }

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

        JNINativeMethod fsMethods[] = {
            {"list0", "(Ljava/io/File;)[Ljava/lang/String;",
             reinterpret_cast<void *>(hooked_unix_list0)},
        };
        api_->hookJniNativeMethods(env_, "java/io/UnixFileSystem", fsMethods, 1);
        orig_unix_list0 = reinterpret_cast<jobjectArray (*)(JNIEnv *, jobject, jobject)>(fsMethods[0].fnPtr);

        if (g_is_mslg_rdp) {
            JNINativeMethod rtMethods[] = {
                {"nativeLoad", "(Ljava/lang/String;Ljava/lang/ClassLoader;Ljava/lang/Class;)Ljava/lang/String;",
                 reinterpret_cast<void *>(hooked_runtime_native_load)},
            };
            api_->hookJniNativeMethods(env_, "java/lang/Runtime", rtMethods, 1);
            orig_runtime_native_load = reinterpret_cast<jstring (*)(JNIEnv *, jclass, jstring, jobject, jclass)>(rtMethods[0].fnPtr);
            LOGI("Hooked Runtime.nativeLoad (%p) for dynamic PC Frame multi-window resize",
                 (void *)orig_runtime_native_load);
        }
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
