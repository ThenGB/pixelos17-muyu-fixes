#include <android/log.h>
#include <elf.h>
#include <jni.h>
#include <link.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/system_properties.h>
#include <unistd.h>

#include "dex_payload.h"
#include "zygisk.hpp"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  "MuyuAudioSettings", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "MuyuAudioSettings", __VA_ARGS__)
#define BTLOGI(...) __android_log_print(ANDROID_LOG_INFO,  "MuyuBtLL", __VA_ARGS__)
#define BTLOGW(...) __android_log_print(ANDROID_LOG_WARN,  "MuyuBtLL", __VA_ARGS__)
#define BTLOGE(...) __android_log_print(ANDROID_LOG_ERROR, "MuyuBtLL", __VA_ARGS__)

namespace {

// =============================================================================
// PART 1: com.android.settings Sound Settings UI Hook
// =============================================================================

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
    jstring entryName = env->NewStringUTF("com.muyu.audiorouter.settings.SoundSettingsHook");
    jclass entryClass = (loadClassMid && entryName)
            ? (jclass) env->CallObjectMethod(dexCl, loadClassMid, entryName)
            : nullptr;
    if (!entryClass || env->ExceptionCheck()) {
        logAndClearException(env, "loadClass SoundSettingsHook");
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
        logAndClearException(env, "SoundSettingsHook.install");
    } else {
        LOGI("Injected SoundSettingsHook into com.android.settings");
    }

    vm->DetachCurrentThread();
    return nullptr;
}

// =============================================================================
// PART 2: com.android.bluetooth Native QTI WCN785x Low-Latency HCI Engine
//
// Intercepts Qualcomm Split-A2DP Single-VSC (opcode 0xFC0A) via the writable
// .data function pointer slot of btm_client_interface.vendor.BTM_VendorSpecificCommand
// in /apex/com.android.bt/lib64/libbluetooth_jni.so:
//   - Subopcode 0x0A (VS_QHCI_A2DP_OFFLOAD_START): replaces hardcoded ttp=150ms
//     with low-latency TTP (45ms ULL / 60ms LL / sink ttp_ll_0) when active!
//   - Subopcode 0x13 (VS_QHCI_ENCODER_MODE_CHANGE): replaces hardcoded HQ (0x1000)
//     with 0x4000 (ULTRA_LOW_LATENCY) or 0x2000 (LOW_LATENCY) when active!
//   - Live zero-glitch dynamic switching: watches persist.bluetooth.muyu_ll_mode
//     and immediately dispatches 0xFC0A sub 0x13 on active aptX Adaptive stream!
// =============================================================================

static constexpr uint16_t kHciQtiA2dpOpcode = 0xFC0A;
static constexpr uint8_t  kSubQtiOffloadStart = 0x0A;
static constexpr uint8_t  kSubQtiOffloadStop  = 0x05;
static constexpr uint8_t  kSubQtiEncModeChg   = 0x13;
static constexpr uint8_t  kQtiCodecAptxAd     = 10;
static constexpr uint8_t  kQtiEncModeChgId    = 5;

static constexpr uint16_t kAptxModeHq  = 0x1000;
static constexpr uint16_t kAptxModeLl  = 0x2000;
static constexpr uint16_t kAptxModeUll = 0x4000;

using BtmVscFn = void (*)(uint16_t opcode, uint8_t param_len, uint8_t *p_param_buf, void *p_cback);

static BtmVscFn g_orig_btm_vsc = nullptr;
static volatile bool g_qti_stream_active = false;
static volatile uint16_t g_last_sent_mode = 0;
static volatile uint16_t g_last_applied_ttp = 150;
static volatile uint8_t g_sink_ttp_ll0 = 0;
static volatile uint8_t g_sink_ttp_ll1 = 0;

static uint16_t readDesiredAptxMode() {
    char val[PROP_VALUE_MAX] = {};
    int n = __system_property_get("persist.bluetooth.muyu_ll_mode", val);
    if (n <= 0) {
        n = __system_property_get("debug.muyu.bt_ll_mode", val);
    }
    if (n > 0) {
        if (strcmp(val, "ull") == 0 || strcmp(val, "0x4000") == 0 || strcmp(val, "4000") == 0) {
            return kAptxModeUll;
        }
        if (strcmp(val, "ll") == 0 || strcmp(val, "0x2000") == 0 || strcmp(val, "2000") == 0) {
            return kAptxModeLl;
        }
    }
    return kAptxModeHq;
}

static uint16_t readDesiredTtpMs(uint16_t mode, uint8_t sink_ll0) {
    if (mode == kAptxModeHq) return 150;

    char val[PROP_VALUE_MAX] = {};
    int n = __system_property_get("persist.bluetooth.muyu_ll_ttp", val);
    if (n > 0) {
        int custom = atoi(val);
        if (custom >= 30 && custom <= 200) {
            return static_cast<uint16_t>(custom);
        }
    }

    uint16_t target = (mode == kAptxModeUll) ? 45 : 60;
    // Respect earbuds' own advertised LL TTP lower bound if it is already tighter
    if (sink_ll0 >= 30 && sink_ll0 <= 90) {
        if (mode == kAptxModeUll) {
            // ULL targets 45ms, or sink_ll0 if sink advertises <= 50ms
            target = (sink_ll0 < 45) ? sink_ll0 : 45;
        } else {
            target = (sink_ll0 < 60) ? sink_ll0 : 60;
        }
    }
    return target;
}

static void sendQtiEncoderModeLive(uint16_t enc_mode) {
    BtmVscFn fn = __atomic_load_n(&g_orig_btm_vsc, __ATOMIC_ACQUIRE);
    if (!fn) return;
    uint8_t cmd[6] = {
        kSubQtiEncModeChg,
        1,
        kQtiEncModeChgId,
        2,
        static_cast<uint8_t>(enc_mode & 0xFF),
        static_cast<uint8_t>((enc_mode >> 8) & 0xFF)
    };
    __atomic_store_n(&g_last_sent_mode, enc_mode, __ATOMIC_RELEASE);
    fn(kHciQtiA2dpOpcode, sizeof(cmd), cmd, nullptr);
    BTLOGI("Live-switched WCN785x aptX-Adaptive encoder mode -> 0x%04x", enc_mode);
}

static void hookedBtmVendorSpecificCommand(
        uint16_t opcode, uint8_t param_len, uint8_t *p_param_buf, void *p_cback) {
    BtmVscFn orig = __atomic_load_n(&g_orig_btm_vsc, __ATOMIC_ACQUIRE);
    if (!orig) return;

    if (opcode == kHciQtiA2dpOpcode && p_param_buf != nullptr && param_len > 0) {
        uint8_t sub = p_param_buf[0];

        if (sub == kSubQtiOffloadStart && param_len >= 40 && param_len <= 128 &&
            p_param_buf[1] == kQtiCodecAptxAd) {
            uint8_t mod[128];
            memcpy(mod, p_param_buf, param_len);

            // CIE starts at mod[22]; ttp_ll_0 = CIE[11] = mod[33], ttp_ll_1 = mod[34]
            uint8_t sink_ll0 = mod[33];
            uint8_t sink_ll1 = mod[34];
            uint8_t sink_hq0 = mod[35];
            uint8_t sink_hq1 = mod[36];
            __atomic_store_n(&g_sink_ttp_ll0, sink_ll0, __ATOMIC_RELEASE);
            __atomic_store_n(&g_sink_ttp_ll1, sink_ll1, __ATOMIC_RELEASE);

            uint16_t orig_ttp = static_cast<uint16_t>(mod[20]) |
                                (static_cast<uint16_t>(mod[21]) << 8);
            uint16_t desired_mode = readDesiredAptxMode();
            uint16_t new_ttp = readDesiredTtpMs(desired_mode, sink_ll0);

            mod[20] = static_cast<uint8_t>(new_ttp & 0xFF);
            mod[21] = static_cast<uint8_t>((new_ttp >> 8) & 0xFF);

            __atomic_store_n(&g_qti_stream_active, true, __ATOMIC_RELEASE);
            __atomic_store_n(&g_last_applied_ttp, new_ttp, __ATOMIC_RELEASE);
            __atomic_store_n(&g_last_sent_mode, 0, __ATOMIC_RELEASE);

            BTLOGI("Intercepted QTI offload start: mode=0x%04x ttp=%ums (was %ums) sink_ttp=[LL:%u..%u HQ:%u..%u] sr=0x%04x",
                   desired_mode, new_ttp, orig_ttp, sink_ll0, sink_ll1, sink_hq0, sink_hq1,
                   static_cast<uint16_t>(mod[9]) | (static_cast<uint16_t>(mod[10]) << 8));
            orig(opcode, param_len, mod, p_cback);
            return;
        }

        if (sub == kSubQtiEncModeChg && param_len == 6 &&
            p_param_buf[2] == kQtiEncModeChgId && p_param_buf[3] == 2) {
            uint8_t mod[6];
            memcpy(mod, p_param_buf, 6);
            uint16_t orig_mode = static_cast<uint16_t>(mod[4]) |
                                 (static_cast<uint16_t>(mod[5]) << 8);
            uint16_t desired_mode = readDesiredAptxMode();
            mod[4] = static_cast<uint8_t>(desired_mode & 0xFF);
            mod[5] = static_cast<uint8_t>((desired_mode >> 8) & 0xFF);

            __atomic_store_n(&g_last_sent_mode, desired_mode, __ATOMIC_RELEASE);
            BTLOGI("Intercepted QTI encoder mode: 0x%04x (was 0x%04x, ttp=%ums)",
                   desired_mode, orig_mode,
                   __atomic_load_n(&g_last_applied_ttp, __ATOMIC_ACQUIRE));
            orig(opcode, param_len, mod, p_cback);
            return;
        }

        if (sub == kSubQtiOffloadStop) {
            __atomic_store_n(&g_qti_stream_active, false, __ATOMIC_RELEASE);
            __atomic_store_n(&g_last_sent_mode, 0, __ATOMIC_RELEASE);
        }
    }

    orig(opcode, param_len, p_param_buf, p_cback);
}

struct SegRange {
    uintptr_t start;
    uintptr_t end;
    uint32_t flags;
};

struct BtLibInfo {
    bool found;
    uintptr_t base;
    SegRange segs[16];
    int seg_count;
};

static int findBtLibCallback(struct dl_phdr_info *info, size_t, void *data) {
    if (!info || !info->dlpi_name || !data) return 0;
    if (strstr(info->dlpi_name, "libbluetooth_jni.so") == nullptr) return 0;

    BtLibInfo *out = reinterpret_cast<BtLibInfo *>(data);
    out->found = true;
    out->base = static_cast<uintptr_t>(info->dlpi_addr);
    out->seg_count = 0;

    for (ElfW(Half) i = 0; i < info->dlpi_phnum && out->seg_count < 16; ++i) {
        const ElfW(Phdr) &ph = info->dlpi_phdr[i];
        if (ph.p_type != PT_LOAD || ph.p_memsz == 0) continue;
        SegRange &r = out->segs[out->seg_count++];
        r.start = out->base + ph.p_vaddr;
        r.end = r.start + ph.p_memsz;
        r.flags = ph.p_flags;
    }
    return 1;
}

static bool addrHasFlags(const BtLibInfo &lib, uintptr_t addr, uint32_t req_flags) {
    for (int i = 0; i < lib.seg_count; ++i) {
        if (addr >= lib.segs[i].start && addr + 8 <= lib.segs[i].end &&
            (lib.segs[i].flags & req_flags) == req_flags) {
            return true;
        }
    }
    return false;
}

// Version-resilient ARM64 scanner for offload_vendor_callback's QTI mode send:
//   adrp xM, #page
//   mov  xR, #0x113
//   ...
//   movk xR, #0x205, lsl #16
//   ldr  xM, [xM, #imm12*8]
//   mov  w0, #0xfc0a
//   movk xR, #0x1000, lsl #32
static uintptr_t findBtmVscSlot(const BtLibInfo &lib) {
    for (int s = 0; s < lib.seg_count; ++s) {
        if ((lib.segs[s].flags & (PF_R | PF_X)) != (PF_R | PF_X)) continue;
        uintptr_t start = lib.segs[s].start;
        uintptr_t end = lib.segs[s].end;
        if (end <= start + 64) continue;

        const uint32_t *insns = reinterpret_cast<const uint32_t *>(start);
        size_t count = (end - start) / 4;

        for (size_t i = 4; i + 8 < count; ++i) {
            // mov w0, #0xfc0a == 0x529f8140
            if (insns[i] != 0x529f8140u) continue;

            // Check window [i-5 .. i+5] for mov xR,#0x113, movk xR,#0x205<<16, movk xR,#0x1000<<32
            int regR = -1;
            bool has113 = false, has205 = false, has1000 = false;
            for (int d = -5; d <= 5; ++d) {
                uint32_t w = insns[i + d];
                if ((w & 0xFFFFFFE0u) == 0xd2802260u) {
                    regR = static_cast<int>(w & 0x1Fu);
                    has113 = true;
                }
            }
            if (!has113 || regR < 0) continue;

            for (int d = -5; d <= 5; ++d) {
                uint32_t w = insns[i + d];
                if (w == (0xf2a040a0u | static_cast<uint32_t>(regR))) has205 = true;
                if (w == (0xf2c20000u | static_cast<uint32_t>(regR))) has1000 = true;
            }
            if (!has205 || !has1000) continue;

            // Found exact offload_vendor_callback QTI send! Now decode adrp xM + ldr xM,[xM,#off]
            for (int a = -6; a <= 2; ++a) {
                uint32_t adrp = insns[i + a];
                if ((adrp & 0x9F000000u) != 0x90000000u) continue;
                uint32_t regM = adrp & 0x1Fu;
                int64_t immlo = (adrp >> 29) & 0x3u;
                int64_t immhi = (adrp >> 5) & 0x7FFFFu;
                int64_t imm = (immhi << 2) | immlo;
                if (imm & (1LL << 20)) imm -= (1LL << 21);
                uintptr_t adrp_pc = start + (i + a) * 4;
                uintptr_t page = (adrp_pc & ~static_cast<uintptr_t>(0xFFF)) +
                                 static_cast<uintptr_t>(imm << 12);

                for (int l = a + 1; l <= 4; ++l) {
                    uint32_t ldr = insns[i + l];
                    // ldr xM, [xM, #imm12*8]: 0xF9400000 | (imm12<<10) | (rn<<5) | rt
                    if ((ldr & 0xFFC00000u) != 0xf9400000u) continue;
                    uint32_t rn = (ldr >> 5) & 0x1Fu;
                    uint32_t rt = ldr & 0x1Fu;
                    if (rn != regM || rt != regM) continue;
                    uintptr_t imm12 = (ldr >> 10) & 0xFFFu;
                    uintptr_t slot = page + (imm12 << 3);

                    if ((slot & 7u) == 0 && addrHasFlags(lib, slot, PF_R | PF_W)) {
                        uintptr_t target_fn = *reinterpret_cast<const uintptr_t *>(slot);
                        if (addrHasFlags(lib, target_fn, PF_R | PF_X)) {
                            BTLOGI("Matched QTI VSC site +0x%lx -> slot +0x%lx (orig +0x%lx)",
                                   static_cast<unsigned long>((start + i * 4) - lib.base),
                                   static_cast<unsigned long>(slot - lib.base),
                                   static_cast<unsigned long>(target_fn - lib.base));
                            return slot;
                        }
                    }
                }
            }
        }
    }
    return 0;
}

static void *btLowLatencyWorker(void *) {
    BTLOGI("MuyuBtLL native engine started in com.android.bluetooth (pid=%d)", getpid());

    BtLibInfo lib = {};
    for (int tries = 0; tries < 300; ++tries) {
        memset(&lib, 0, sizeof(lib));
        dl_iterate_phdr(findBtLibCallback, &lib);
        if (lib.found) break;
        usleep(200 * 1000);
    }

    if (!lib.found) {
        BTLOGW("Timed out waiting for libbluetooth_jni.so");
        return nullptr;
    }

    uintptr_t slot_addr = findBtmVscSlot(lib);
    if (slot_addr == 0) {
        BTLOGW("QTI aptX-Adaptive VSC slot not found in libbluetooth_jni.so (unpatched ROM?)");
        return nullptr;
    }

    auto *slot_ptr = reinterpret_cast<BtmVscFn *>(slot_addr);
    BtmVscFn orig = __atomic_load_n(slot_ptr, __ATOMIC_ACQUIRE);
    if (!orig || orig == hookedBtmVendorSpecificCommand) {
        BTLOGW("Unexpected BTM_VendorSpecificCommand slot value");
        return nullptr;
    }

    __atomic_store_n(&g_orig_btm_vsc, orig, __ATOMIC_RELEASE);
    __atomic_store_n(slot_ptr, hookedBtmVendorSpecificCommand, __ATOMIC_RELEASE);
    BTLOGI("Hooked BTM_VendorSpecificCommand successfully! Dynamic QTI aptX LL/ULL engine ACTIVE.");

    // Live zero-glitch dynamic mode switcher loop:
    // 80ms fast poll while aptX Adaptive stream is active, 400ms low-power sleep when idle (5x fewer wakeups!)
    while (true) {
        bool active = __atomic_load_n(&g_qti_stream_active, __ATOMIC_ACQUIRE);
        usleep(active ? (80 * 1000) : (400 * 1000));
        if (!__atomic_load_n(&g_qti_stream_active, __ATOMIC_ACQUIRE)) continue;

        uint16_t desired = readDesiredAptxMode();
        uint16_t last = __atomic_load_n(&g_last_sent_mode, __ATOMIC_ACQUIRE);
        if (last != 0 && desired != last) {
            sendQtiEncoderModeLive(desired);
        }
    }
    return nullptr;
}

// =============================================================================
// ZYGISK MODULE ENTRY
// =============================================================================

enum TargetKind {
    TARGET_NONE = 0,
    TARGET_SETTINGS = 1,
    TARGET_BLUETOOTH = 2,
};

class AudioSettingsModule : public zygisk::ModuleBase {
public:
    void onLoad(zygisk::Api *api, JNIEnv *env) override {
        this->api = api;
        this->env = env;
    }

    void preAppSpecialize(zygisk::AppSpecializeArgs *args) override {
        target = TARGET_NONE;
        if (!args || !args->nice_name) {
            api->setOption(zygisk::DLCLOSE_MODULE_LIBRARY);
            return;
        }
        const char *name = env->GetStringUTFChars(args->nice_name, nullptr);
        if (name) {
            if (strcmp(name, "com.android.settings") == 0) {
                target = TARGET_SETTINGS;
            } else if (strcmp(name, "com.android.bluetooth") == 0) {
                target = TARGET_BLUETOOTH;
            }
            env->ReleaseStringUTFChars(args->nice_name, name);
        }
        if (target == TARGET_NONE) {
            api->setOption(zygisk::DLCLOSE_MODULE_LIBRARY);
        }
    }

    void postAppSpecialize(const zygisk::AppSpecializeArgs *) override {
        if (target == TARGET_SETTINGS) {
            JavaVM *vm = nullptr;
            if (env->GetJavaVM(&vm) == JNI_OK && vm != nullptr) {
                pthread_t tid;
                if (pthread_create(&tid, nullptr, injectWorker, vm) == 0) {
                    pthread_detach(tid);
                } else {
                    LOGE("pthread_create failed (settings)");
                }
            }
        } else if (target == TARGET_BLUETOOTH) {
            pthread_t tid;
            if (pthread_create(&tid, nullptr, btLowLatencyWorker, nullptr) == 0) {
                pthread_detach(tid);
            } else {
                BTLOGE("pthread_create failed (bluetooth)");
            }
        }
    }

    void preServerSpecialize(zygisk::ServerSpecializeArgs *) override {
        api->setOption(zygisk::DLCLOSE_MODULE_LIBRARY);
    }

private:
    zygisk::Api *api = nullptr;
    JNIEnv *env = nullptr;
    TargetKind target = TARGET_NONE;
};

}  // namespace

REGISTER_ZYGISK_MODULE(AudioSettingsModule)
