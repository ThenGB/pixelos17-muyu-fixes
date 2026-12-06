#include <android/log.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <linux/input.h>
#include <poll.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

#include "dex_payload.h"
#include "zygisk.hpp"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  "MuyuKbdOSD", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "MuyuKbdOSD", __VA_ARGS__)

static constexpr uint8_t EVT_VOL_UP   = 1;
static constexpr uint8_t EVT_VOL_DOWN = 2;
static constexpr uint8_t EVT_VOL_MUTE = 3;
static constexpr uint8_t EVT_BRI_UP   = 4;
static constexpr uint8_t EVT_BRI_DOWN = 5;
static constexpr uint8_t EVT_CAPS_ON  = 6;
static constexpr uint8_t EVT_CAPS_OFF = 7;

namespace {

// =========================================================================
// ROOT COMPANION: ZERO-CPU EVDEV WATCHER FOR HARDWARE KEYBOARD KEYS
// =========================================================================

static constexpr int MAX_EVDEVS = 12;

struct EvdevNode {
    int fd;
    char path[64];
    uint16_t vendor;
    uint16_t product;
    bool hasCapsLed;
};

static bool testBit(const uint8_t *bits, int bit) {
    return (bits[bit / 8] & (1u << (bit % 8))) != 0;
}

static bool nodeSupportsCapsLed(int fd) {
    uint8_t evBits[(EV_MAX / 8) + 1] = {0};
    if (ioctl(fd, EVIOCGBIT(0, sizeof(evBits)), evBits) < 0) return false;
    if (!testBit(evBits, EV_LED)) return false;
    uint8_t ledBits[(LED_MAX / 8) + 1] = {0};
    if (ioctl(fd, EVIOCGBIT(EV_LED, sizeof(ledBits)), ledBits) < 0) return false;
    return testBit(ledBits, LED_CAPSL);
}

static int readSysfsCapsLed() {
    DIR *dir = opendir("/sys/class/leds");
    if (!dir) return -1;
    int found = -1;
    struct dirent *ent;
    while ((ent = readdir(dir)) != nullptr) {
        if (strstr(ent->d_name, "capslock") == nullptr) continue;
        char p[192];
        snprintf(p, sizeof(p), "/sys/class/leds/%s/brightness", ent->d_name);
        int fd = open(p, O_RDONLY | O_CLOEXEC);
        if (fd < 0) continue;
        char buf[16] = {0};
        ssize_t n = read(fd, buf, sizeof(buf) - 1);
        close(fd);
        if (n > 0) {
            int v = atoi(buf) > 0 ? 1 : 0;
            if (v == 1) {
                closedir(dir);
                return 1;
            }
            found = 0;
        }
    }
    closedir(dir);
    return found;
}

static int readAuthoritativeCapsLed(const EvdevNode *nodes, int nodeCount) {
    // 1. Live kernel LED sysfs updates immediately when Android InputReader toggles LED_CAPSL
    int sysfsVal = readSysfsCapsLed();
    if (sysfsVal >= 0) return sysfsVal;

    // 2. Fallback: EVIOCGLED strictly on nodes that expose LED_CAPSL
    int found = -1;
    for (int i = 0; i < nodeCount; ++i) {
        if (nodes[i].fd < 0 || !nodes[i].hasCapsLed) continue;
        uint8_t leds[(LED_MAX / 8) + 1] = {0};
        if (ioctl(nodes[i].fd, EVIOCGLED(sizeof(leds)), leds) >= 0) {
            int val = (leds[LED_CAPSL / 8] & (1u << (LED_CAPSL % 8))) ? 1 : 0;
            if (val == 1) return 1;
            found = 0;
        }
    }
    return found;
}

static bool isTargetKeyboardNode(int fd, struct input_id *outId) {
    struct input_id id {};
    if (ioctl(fd, EVIOCGID, &id) < 0) return false;
    if (outId) *outId = id;

    // 1. Xiaomi Pad 7 Pro Magnetic Keyboard (15d9:00a3 Keyboard, 15d9:00a4 Consumer)
    if (id.vendor == 0x15d9 && (id.product == 0x00a3 || id.product == 0x00a4)) {
        return true;
    }

    // 2. External USB or Bluetooth hardware keyboard (never tablet side buttons!)
    if (id.bustype == BUS_USB || id.bustype == BUS_BLUETOOTH) {
        char name[128] = {0};
        ioctl(fd, EVIOCGNAME(sizeof(name) - 1), name);
        if (strstr(name, "Pen") || strstr(name, "Stylus") || strstr(name, "Mouse")) {
            return false;
        }
        uint8_t keyBits[(KEY_MAX / 8) + 1] = {0};
        if (ioctl(fd, EVIOCGBIT(EV_KEY, sizeof(keyBits)), keyBits) >= 0) {
            if (testBit(keyBits, KEY_CAPSLOCK)
                    || testBit(keyBits, KEY_BRIGHTNESSUP)
                    || (testBit(keyBits, KEY_A) && testBit(keyBits, KEY_VOLUMEUP))) {
                return true;
            }
        }
    }
    return false;
}

static void closeAllNodes(EvdevNode *nodes, int *count) {
    for (int i = 0; i < *count; ++i) {
        if (nodes[i].fd >= 0) close(nodes[i].fd);
        nodes[i].fd = -1;
    }
    *count = 0;
}

static void scanKeyboardNodes(EvdevNode *nodes, int *count) {
    DIR *dir = opendir("/dev/input");
    if (!dir) return;

    struct dirent *ent;
    while ((ent = readdir(dir)) != nullptr && *count < MAX_EVDEVS) {
        if (strncmp(ent->d_name, "event", 5) != 0) continue;
        char path[64];
        snprintf(path, sizeof(path), "/dev/input/%s", ent->d_name);

        bool already = false;
        for (int i = 0; i < *count; ++i) {
            if (strcmp(nodes[i].path, path) == 0) {
                already = true;
                break;
            }
        }
        if (already) continue;

        int fd = open(path, O_RDONLY | O_NONBLOCK | O_CLOEXEC);
        if (fd < 0) continue;

        struct input_id id {};
        if (isTargetKeyboardNode(fd, &id)) {
            nodes[*count].fd = fd;
            strncpy(nodes[*count].path, path, sizeof(nodes[*count].path) - 1);
            nodes[*count].path[sizeof(nodes[*count].path) - 1] = '\0';
            nodes[*count].vendor = id.vendor;
            nodes[*count].product = id.product;
            nodes[*count].hasCapsLed = nodeSupportsCapsLed(fd);
            LOGI("Companion watching %s (vid=%04x pid=%04x capsLed=%d)",
                 path, id.vendor, id.product, nodes[*count].hasCapsLed ? 1 : 0);
            (*count)++;
        } else {
            close(fd);
        }
    }
    closedir(dir);
}

static bool sendEvent(int clientFd, uint8_t code) {
    uint8_t pkt[4] = {code, 0, 0, 0};
    ssize_t n = send(clientFd, pkt, sizeof(pkt), MSG_NOSIGNAL);
    return n == (ssize_t) sizeof(pkt);
}

static void companionHandler(int clientFd) {
    LOGI("Companion connected (fd=%d)", clientFd);
    EvdevNode nodes[MAX_EVDEVS];
    int nodeCount = 0;
    for (int i = 0; i < MAX_EVDEVS; ++i) nodes[i].fd = -1;

    scanKeyboardNodes(nodes, &nodeCount);

    int lastCapsLed = readAuthoritativeCapsLed(nodes, nodeCount);
    if (lastCapsLed < 0) lastCapsLed = 0;
    bool capsEmittedForPress = false;
    bool checkCapsOnDown = false;
    bool checkCapsOnUp = false;

    while (true) {
        struct pollfd pfds[MAX_EVDEVS + 1];
        pfds[0].fd = clientFd;
        pfds[0].events = POLLIN | POLLHUP | POLLERR | POLLRDHUP;
        pfds[0].revents = 0;

        for (int i = 0; i < nodeCount; ++i) {
            pfds[i + 1].fd = nodes[i].fd;
            pfds[i + 1].events = POLLIN;
            pfds[i + 1].revents = 0;
        }

        int rc = poll(pfds, (nfds_t)(nodeCount + 1), 3000);
        if (rc < 0) {
            if (errno == EINTR) continue;
            break;
        }

        // Check if SystemUI client disconnected
        if (pfds[0].revents & (POLLHUP | POLLERR | POLLRDHUP)) {
            LOGI("Companion client disconnected, exiting handler");
            break;
        }
        if (pfds[0].revents & POLLIN) {
            char drain[16];
            ssize_t r = recv(clientFd, drain, sizeof(drain), MSG_DONTWAIT);
            if (r == 0) {
                LOGI("Companion client EOF, exiting handler");
                break;
            }
        }

        if (rc == 0) {
            int prevCount = nodeCount;
            scanKeyboardNodes(nodes, &nodeCount);
            if (nodeCount > prevCount) {
                int seeded = readAuthoritativeCapsLed(nodes, nodeCount);
                if (seeded >= 0) lastCapsLed = seeded;
            }
            continue;
        }

        bool needRescan = false;
        for (int i = 0; i < nodeCount; ++i) {
            short rev = pfds[i + 1].revents;
            if (rev & (POLLERR | POLLHUP | POLLNVAL)) {
                needRescan = true;
                continue;
            }
            if (!(rev & POLLIN)) continue;

            struct input_event ev;
            while (true) {
                ssize_t n = read(nodes[i].fd, &ev, sizeof(ev));
                if (n < 0) {
                    if (errno == EAGAIN || errno == EWOULDBLOCK) break;
                    needRescan = true;
                    break;
                }
                if (n != (ssize_t) sizeof(ev)) break;

                uint8_t outEvt = 0;

                // NOTE: Deliberately ignore ev.type == EV_LED from the evdev read stream!
                // Linux evdev queues EV_LED without a SYN_REPORT on xiaomi_keyboard, so EV_LED
                // only flushes on the *next* keypress (always delivering the stale/inverted state).
                // Instead, we read the live authoritative LED state directly from sysfs/EVIOCGLED.
                if (ev.type == EV_KEY) {
                    if (ev.code == KEY_VOLUMEUP && (ev.value == 1 || ev.value == 2)) {
                        outEvt = EVT_VOL_UP;
                    } else if (ev.code == KEY_VOLUMEDOWN && (ev.value == 1 || ev.value == 2)) {
                        outEvt = EVT_VOL_DOWN;
                    } else if (ev.code == KEY_MUTE && ev.value == 1) {
                        outEvt = EVT_VOL_MUTE;
                    } else if (ev.code == KEY_BRIGHTNESSUP && (ev.value == 1 || ev.value == 2)) {
                        outEvt = EVT_BRI_UP;
                    } else if (ev.code == KEY_BRIGHTNESSDOWN && (ev.value == 1 || ev.value == 2)) {
                        outEvt = EVT_BRI_DOWN;
                    } else if (ev.code == KEY_CAPSLOCK && ev.value == 1) {
                        int pre = readAuthoritativeCapsLed(nodes, nodeCount);
                        if (pre >= 0) lastCapsLed = pre;
                        capsEmittedForPress = false;
                        checkCapsOnDown = true;
                    } else if (ev.code == KEY_CAPSLOCK && ev.value == 0) {
                        if (!capsEmittedForPress) {
                            checkCapsOnUp = true;
                        }
                    }
                }

                if (outEvt != 0) {
                    if (!sendEvent(clientFd, outEvt)) {
                        closeAllNodes(nodes, &nodeCount);
                        close(clientFd);
                        return;
                    }
                }
            }
        }

        // Check keyboards that toggle Caps Lock LED immediately on key DOWN (~20ms)
        if (checkCapsOnDown) {
            checkCapsOnDown = false;
            usleep(20 * 1000);
            int cur = readAuthoritativeCapsLed(nodes, nodeCount);
            if (cur >= 0 && cur != lastCapsLed) {
                LOGI("CapsLock DOWN transition: %d -> %d", lastCapsLed, cur);
                lastCapsLed = cur;
                capsEmittedForPress = true;
                if (!sendEvent(clientFd, cur ? EVT_CAPS_ON : EVT_CAPS_OFF)) {
                    closeAllNodes(nodes, &nodeCount);
                    close(clientFd);
                    return;
                }
            }
        }

        // Android InputFlinger toggles Caps Lock LED on key UP (e.g. Xiaomi Magnetic Keyboard ~15-35ms after UP).
        // Poll live sysfs/EVIOCGLED every 10ms (up to 160ms) until the true new LED state lands!
        if (checkCapsOnUp) {
            checkCapsOnUp = false;
            for (int attempt = 0; attempt < 16 && !capsEmittedForPress; ++attempt) {
                usleep(10 * 1000);
                int cur = readAuthoritativeCapsLed(nodes, nodeCount);
                if (cur >= 0 && cur != lastCapsLed) {
                    LOGI("CapsLock UP transition: %d -> %d (after %dms)", lastCapsLed, cur, (attempt + 1) * 10);
                    lastCapsLed = cur;
                    capsEmittedForPress = true;
                    if (!sendEvent(clientFd, cur ? EVT_CAPS_ON : EVT_CAPS_OFF)) {
                        closeAllNodes(nodes, &nodeCount);
                        close(clientFd);
                        return;
                    }
                    break;
                }
            }
        }

        if (needRescan) {
            closeAllNodes(nodes, &nodeCount);
            usleep(200 * 1000);
            scanKeyboardNodes(nodes, &nodeCount);
            int seeded = readAuthoritativeCapsLed(nodes, nodeCount);
            if (seeded >= 0) lastCapsLed = seeded;
        }
    }

    closeAllNodes(nodes, &nodeCount);
    close(clientFd);
}

// =========================================================================
// SYSTEMUI PROCESS: IN-MEMORY DEX LOADER + SOCKET EVENT READER
// =========================================================================

struct WorkerArgs {
    JavaVM *vm;
    int companionFd;
};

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

static void *systemUiWorker(void *arg) {
    WorkerArgs *w = reinterpret_cast<WorkerArgs *>(arg);
    JavaVM *vm = w->vm;
    int fd = w->companionFd;
    free(w);

    if (!vm) {
        if (fd >= 0) close(fd);
        return nullptr;
    }

    JNIEnv *env = nullptr;
    if (vm->AttachCurrentThread(&env, nullptr) != JNI_OK || !env) {
        LOGE("AttachCurrentThread failed");
        if (fd >= 0) close(fd);
        return nullptr;
    }

    jclass atClass = env->FindClass("android/app/ActivityThread");
    jmethodID curAppMid = atClass
            ? env->GetStaticMethodID(atClass, "currentApplication", "()Landroid/app/Application;")
            : nullptr;
    if (!curAppMid || env->ExceptionCheck()) {
        logAndClearException(env, "ActivityThread.currentApplication");
        if (fd >= 0) close(fd);
        vm->DetachCurrentThread();
        return nullptr;
    }

    jobject app = nullptr;
    for (int i = 0; i < 160; ++i) {
        app = env->CallStaticObjectMethod(atClass, curAppMid);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            app = nullptr;
        }
        if (app != nullptr) break;
        usleep(150 * 1000);
    }

    if (!app) {
        LOGE("Timed out waiting for SystemUI Application");
        if (fd >= 0) close(fd);
        vm->DetachCurrentThread();
        return nullptr;
    }

    jclass ctxClass = env->FindClass("android/content/Context");
    jmethodID getClMid = ctxClass
            ? env->GetMethodID(ctxClass, "getClassLoader", "()Ljava/lang/ClassLoader;")
            : nullptr;
    jobject appCl = getClMid ? env->CallObjectMethod(app, getClMid) : nullptr;
    if (!appCl || env->ExceptionCheck()) {
        logAndClearException(env, "getClassLoader");
        if (fd >= 0) close(fd);
        vm->DetachCurrentThread();
        return nullptr;
    }

    jbyteArray dexArr = env->NewByteArray((jsize) kDexPayloadSize);
    if (!dexArr || env->ExceptionCheck()) {
        logAndClearException(env, "NewByteArray");
        if (fd >= 0) close(fd);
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
        if (fd >= 0) close(fd);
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
        logAndClearException(env, "InMemoryDexClassLoader");
        if (fd >= 0) close(fd);
        vm->DetachCurrentThread();
        return nullptr;
    }

    jclass clClass = env->FindClass("java/lang/ClassLoader");
    jmethodID loadClassMid = clClass
            ? env->GetMethodID(clClass, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;")
            : nullptr;
    jstring entryName = env->NewStringUTF("com.muyu.kbdosd.KbdOsdEntry");
    jclass entryClass = (loadClassMid && entryName)
            ? (jclass) env->CallObjectMethod(dexCl, loadClassMid, entryName)
            : nullptr;
    if (!entryClass || env->ExceptionCheck()) {
        logAndClearException(env, "loadClass KbdOsdEntry");
        if (fd >= 0) close(fd);
        vm->DetachCurrentThread();
        return nullptr;
    }

    jmethodID installMid = env->GetStaticMethodID(
            entryClass, "install", "(Landroid/app/Application;)V");
    jmethodID onKeyMid = env->GetStaticMethodID(
            entryClass, "onHardwareKey", "(I)V");
    if (!installMid || !onKeyMid || env->ExceptionCheck()) {
        logAndClearException(env, "GetStaticMethodID install/onHardwareKey");
        if (fd >= 0) close(fd);
        vm->DetachCurrentThread();
        return nullptr;
    }

    env->CallStaticVoidMethod(entryClass, installMid, app);
    if (env->ExceptionCheck()) {
        logAndClearException(env, "KbdOsdEntry.install");
    } else {
        LOGI("Injected KbdOsdEntry into com.android.systemui (companionFd=%d)", fd);
    }

    // Blocking read loop on companion socket (0.0% idle CPU, <0.2ms key latency)
    if (fd >= 0) {
        uint8_t pkt[4];
        while (true) {
            ssize_t n = read(fd, pkt, sizeof(pkt));
            if (n == (ssize_t) sizeof(pkt)) {
                env->CallStaticVoidMethod(entryClass, onKeyMid, (jint) pkt[0]);
                if (env->ExceptionCheck()) {
                    logAndClearException(env, "KbdOsdEntry.onHardwareKey");
                }
            } else if (n < 0 && errno == EINTR) {
                continue;
            } else {
                LOGE("Companion socket closed (n=%zd errno=%d)", n, errno);
                break;
            }
        }
        close(fd);
    }

    vm->DetachCurrentThread();
    return nullptr;
}

class KbdOsdModule : public zygisk::ModuleBase {
public:
    void onLoad(zygisk::Api *api, JNIEnv *env) override {
        this->api = api;
        this->env = env;
    }

    void preAppSpecialize(zygisk::AppSpecializeArgs *args) override {
        is_target = false;
        companion_fd = -1;
        if (!args || !args->nice_name) {
            api->setOption(zygisk::DLCLOSE_MODULE_LIBRARY);
            return;
        }
        const char *name = env->GetStringUTFChars(args->nice_name, nullptr);
        if (name) {
            if (strcmp(name, "com.android.systemui") == 0) {
                is_target = true;
            }
            env->ReleaseStringUTFChars(args->nice_name, name);
        }
        if (!is_target) {
            api->setOption(zygisk::DLCLOSE_MODULE_LIBRARY);
            return;
        }
        companion_fd = api->connectCompanion();
        if (companion_fd >= 0) {
            api->exemptFd(companion_fd);
        }
    }

    void postAppSpecialize(const zygisk::AppSpecializeArgs *) override {
        if (!is_target) return;
        JavaVM *vm = nullptr;
        if (env->GetJavaVM(&vm) == JNI_OK && vm != nullptr) {
            WorkerArgs *w = (WorkerArgs *) malloc(sizeof(WorkerArgs));
            if (w) {
                w->vm = vm;
                w->companionFd = companion_fd;
                pthread_t tid;
                if (pthread_create(&tid, nullptr, systemUiWorker, w) == 0) {
                    pthread_detach(tid);
                } else {
                    free(w);
                    if (companion_fd >= 0) close(companion_fd);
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
    bool is_target = false;
    int companion_fd = -1;
};

} // namespace

REGISTER_ZYGISK_MODULE(KbdOsdModule)
REGISTER_ZYGISK_COMPANION(companionHandler)
