#include <android/log.h>
#include <arpa/inet.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <netinet/in.h>
#include <netinet/ip.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/uio.h>
#include <time.h>
#include <unistd.h>

#include <atomic>

#include <enet/enet.h>
extern "C" {
#include "rs.h"
}
#include "uinput_engine.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  "MuyuSunshineJNI", __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  "MuyuSunshineJNI", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "MuyuSunshineJNI", __VA_ARGS__)

// ==================== Wire Structs (100% Moonlight / Sunshine Exact) ====================

#pragma pack(push, 1)

struct RtpPacket {
    uint8_t header;
    uint8_t packetType;
    uint16_t sequenceNumber;
    uint32_t timestamp;
    uint32_t ssrc;
};

struct NvVideoPacket {
    uint32_t streamPacketIndex;
    uint32_t frameIndex;
    uint8_t flags;
    uint8_t extraFlags;
    uint8_t multiFecFlags;
    uint8_t multiFecBlocks;
    uint32_t fecInfo;
};

struct VideoPacketRaw {
    RtpPacket rtp;
    uint8_t reserved[4];
    NvVideoPacket packet;
};

struct VideoShortFrameHeader {
    uint8_t headerType;               // 0x01
    uint16_t frameProcessingLatency;  // 1/10 ms units (LE)
    uint8_t frameType;                // 1=P, 2=IDR
    uint16_t lastPayloadLen;          // LE
    uint8_t unknown[2];
};

struct EncVideoHeader {
    uint8_t iv[12];
    uint32_t frameNumber;
    uint8_t tag[16];
};

struct AudioFecHeader {
    uint8_t fecShardIndex;
    uint8_t payloadType;
    uint16_t baseSequenceNumber;
    uint32_t baseTimestamp;
    uint32_t ssrc;
};

struct ControlHeaderV2 {
    uint16_t type;
    uint16_t payloadLength;
};

struct ControlEncryptedHeader {
    uint16_t encryptedHeaderType; // 0x0001
    uint16_t length;              // sizeof(seq) + 16 tag + inner
    uint32_t seq;
};

struct ControlEncryptedHeaderJumbo {
    uint16_t encryptedHeaderType; // 0x0002
    uint32_t length;
    uint32_t seq;
};

struct NvInputHeader {
    uint32_t size;  // BE (excluding this field)
    uint32_t magic; // LE
};

struct NvMultiControllerPacket {
    NvInputHeader header;
    int16_t headerB;
    int16_t controllerNumber;
    int16_t activeGamepadMask;
    int16_t midB;
    uint16_t buttonFlags;
    uint8_t leftTrigger;
    uint8_t rightTrigger;
    int16_t leftStickX;
    int16_t leftStickY;
    int16_t rightStickX;
    int16_t rightStickY;
    int16_t tailA;
    uint16_t buttonFlags2;
    int16_t tailB;
};

struct NvControllerPacket {
    NvInputHeader header;
    int16_t headerB;
    uint16_t buttonFlags;
    uint8_t leftTrigger;
    uint8_t rightTrigger;
    int16_t leftStickX;
    int16_t leftStickY;
    int16_t rightStickX;
    int16_t rightStickY;
    int32_t tailA;
    int16_t tailB;
};

struct NvRelMousePacket {
    NvInputHeader header;
    int16_t deltaX;
    int16_t deltaY;
};

struct NvAbsMousePacket {
    NvInputHeader header;
    int16_t x;
    int16_t y;
    int16_t unused;
    int16_t width;
    int16_t height;
};

struct NvMouseButtonPacket {
    NvInputHeader header;
    uint8_t button;
};

struct NvScrollPacket {
    NvInputHeader header;
    int16_t scrollAmt1;
    int16_t scrollAmt2;
    int16_t zero3;
};

struct SsHscrollPacket {
    NvInputHeader header;
    int16_t scrollAmount;
};

struct NvKeyboardPacket {
    NvInputHeader header;
    int8_t flags;
    int16_t keyCode;
    int8_t modifiers;
    int16_t zero2;
};

struct SsTouchPacket {
    NvInputHeader header;
    uint8_t eventType;
    uint8_t zero;
    uint16_t rotation;
    uint32_t pointerId;
    float x;
    float y;
    float pressureOrDistance;
    float contactAreaMajor;
    float contactAreaMinor;
};

#pragma pack(pop)

static_assert(sizeof(VideoPacketRaw) == 32, "VideoPacketRaw must be 32 bytes");
static_assert(sizeof(VideoShortFrameHeader) == 8, "VideoShortFrameHeader must be 8 bytes");
static_assert(sizeof(EncVideoHeader) == 32, "EncVideoHeader must be 32 bytes");

static constexpr uint32_t SS_ENC_CONTROL_V2 = 0x01;
static constexpr uint32_t SS_ENC_VIDEO      = 0x02;
static constexpr uint32_t SS_ENC_AUDIO      = 0x04;

static constexpr uint8_t FLAG_CONTAINS_PIC_DATA = 0x01;
static constexpr uint8_t FLAG_EOF               = 0x02;
static constexpr uint8_t FLAG_SOF               = 0x04;
static constexpr uint8_t FLAG_EXTENSION         = 0x10;

// ==================== Dynamic libcrypto.so (ARMv8 Crypto AES-GCM/CBC) ====================

struct EVP_CIPHER;
struct EVP_CIPHER_CTX;

namespace crypto_dl {
    using fn_ctx_new = EVP_CIPHER_CTX* (*)();
    using fn_ctx_free = void (*)(EVP_CIPHER_CTX*);
    using fn_cipher = const EVP_CIPHER* (*)();
    using fn_init = int (*)(EVP_CIPHER_CTX*, const EVP_CIPHER*, void*, const uint8_t*, const uint8_t*);
    using fn_ctrl = int (*)(EVP_CIPHER_CTX*, int, int, void*);
    using fn_update = int (*)(EVP_CIPHER_CTX*, uint8_t*, int*, const uint8_t*, int);
    using fn_final = int (*)(EVP_CIPHER_CTX*, uint8_t*, int*);

    static void* handle = nullptr;
    static fn_ctx_new pNew = nullptr;
    static fn_ctx_free pFree = nullptr;
    static fn_cipher pGcm = nullptr;
    static fn_cipher pCbc = nullptr;
    static fn_init pEncInit = nullptr;
    static fn_init pDecInit = nullptr;
    static fn_ctrl pCtrl = nullptr;
    static fn_update pEncUpd = nullptr;
    static fn_final pEncFin = nullptr;
    static fn_update pDecUpd = nullptr;
    static fn_final pDecFin = nullptr;

    static constexpr int EVP_CTRL_GCM_SET_IVLEN = 0x09;
    static constexpr int EVP_CTRL_GCM_GET_TAG   = 0x10;
    static constexpr int EVP_CTRL_GCM_SET_TAG   = 0x11;

    static bool init() {
        if (handle) return pEncInit != nullptr;
        handle = dlopen("/system/lib64/libcrypto.so", RTLD_NOW);
        if (!handle) handle = dlopen("/apex/com.android.conscrypt/lib64/libcrypto.so", RTLD_NOW);
        if (!handle) handle = dlopen("libcrypto.so", RTLD_NOW);
        if (!handle) {
            LOGE("dlopen libcrypto.so failed: %s", dlerror());
            return false;
        }
        pNew     = (fn_ctx_new) dlsym(handle, "EVP_CIPHER_CTX_new");
        pFree    = (fn_ctx_free)dlsym(handle, "EVP_CIPHER_CTX_free");
        pGcm     = (fn_cipher)  dlsym(handle, "EVP_aes_128_gcm");
        pCbc     = (fn_cipher)  dlsym(handle, "EVP_aes_128_cbc");
        pEncInit = (fn_init)    dlsym(handle, "EVP_EncryptInit_ex");
        pDecInit = (fn_init)    dlsym(handle, "EVP_DecryptInit_ex");
        pCtrl    = (fn_ctrl)    dlsym(handle, "EVP_CIPHER_CTX_ctrl");
        pEncUpd  = (fn_update)  dlsym(handle, "EVP_EncryptUpdate");
        pEncFin  = (fn_final)   dlsym(handle, "EVP_EncryptFinal_ex");
        pDecUpd  = (fn_update)  dlsym(handle, "EVP_DecryptUpdate");
        pDecFin  = (fn_final)   dlsym(handle, "EVP_DecryptFinal_ex");
        return pNew && pFree && pGcm && pCbc && pEncInit && pDecInit && pCtrl && pEncUpd && pEncFin && pDecUpd && pDecFin;
    }

    static bool gcmEncrypt(EVP_CIPHER_CTX* ctx, const uint8_t key[16], const uint8_t* iv, int ivLen,
                           const uint8_t* pt, int len, uint8_t* ct, uint8_t tag[16]) {
        int out1 = 0, out2 = 0;
        if (!pEncInit(ctx, pGcm(), nullptr, nullptr, nullptr)) return false;
        if (!pCtrl(ctx, EVP_CTRL_GCM_SET_IVLEN, ivLen, nullptr)) return false;
        if (!pEncInit(ctx, nullptr, nullptr, key, iv)) return false;
        if (len > 0 && !pEncUpd(ctx, ct, &out1, pt, len)) return false;
        if (!pEncFin(ctx, ct + out1, &out2)) return false;
        if (!pCtrl(ctx, EVP_CTRL_GCM_GET_TAG, 16, tag)) return false;
        return true;
    }

    static bool gcmDecrypt(EVP_CIPHER_CTX* ctx, const uint8_t key[16], const uint8_t* iv, int ivLen,
                           const uint8_t* ct, int len, const uint8_t tag[16], uint8_t* pt) {
        int out1 = 0, out2 = 0;
        if (!pDecInit(ctx, pGcm(), nullptr, nullptr, nullptr)) return false;
        if (!pCtrl(ctx, EVP_CTRL_GCM_SET_IVLEN, ivLen, nullptr)) return false;
        if (!pDecInit(ctx, nullptr, nullptr, key, iv)) return false;
        if (len > 0 && !pDecUpd(ctx, pt, &out1, ct, len)) return false;
        if (!pCtrl(ctx, EVP_CTRL_GCM_SET_TAG, 16, const_cast<uint8_t*>(tag))) return false;
        return pDecFin(ctx, pt + out1, &out2) > 0;
    }

    static int cbcEncrypt(EVP_CIPHER_CTX* ctx, const uint8_t key[16], const uint8_t iv[16],
                          const uint8_t* pt, int len, uint8_t* ct) {
        int out1 = 0, out2 = 0;
        if (!pEncInit(ctx, pCbc(), nullptr, key, iv)) return -1;
        if (!pEncUpd(ctx, ct, &out1, pt, len)) return -1;
        if (!pEncFin(ctx, ct + out1, &out2)) return -1;
        return out1 + out2;
    }
}

// ==================== Dynamic libopus.so (ARM64 NEON Low-Delay CBR) ====================

struct OpusEncoder;
namespace opus_dl {
    using fn_create  = OpusEncoder* (*)(int32_t fs, int channels, int application, int* err);
    using fn_destroy = void (*)(OpusEncoder*);
    using fn_ctl     = int (*)(OpusEncoder*, int req, ...);
    using fn_encode  = int32_t (*)(OpusEncoder*, const int16_t* pcm, int frame_size, uint8_t* data, int32_t max_bytes);

    static void* handle = nullptr;
    static fn_create  pCreate = nullptr;
    static fn_destroy pDestroy = nullptr;
    static fn_ctl     pCtl = nullptr;
    static fn_encode  pEncode = nullptr;

    static constexpr int OPUS_APP_RESTRICTED_LOWDELAY = 2051;
    static constexpr int OPUS_SET_BITRATE_REQ         = 4002;
    static constexpr int OPUS_SET_VBR_REQ             = 4006;
    static constexpr int OPUS_SET_COMPLEXITY_REQ      = 4010;
    static constexpr int OPUS_SET_INBAND_FEC_REQ      = 4012;
    static constexpr int OPUS_SET_PACKET_LOSS_PERC    = 4014;

    static bool init() {
        if (handle) return pEncode != nullptr;
        handle = dlopen("/data/local/tmp/libmuyu_opus.so", RTLD_NOW);
        if (!handle) handle = dlopen("/apex/com.android.media.swcodec/lib64/libopus.so", RTLD_NOW);
        if (!handle) handle = dlopen("libopus.so", RTLD_NOW);
        if (!handle) {
            LOGE("dlopen libopus.so failed: %s", dlerror());
            return false;
        }
        pCreate  = (fn_create) dlsym(handle, "opus_encoder_create");
        pDestroy = (fn_destroy)dlsym(handle, "opus_encoder_destroy");
        pCtl     = (fn_ctl)    dlsym(handle, "opus_encoder_ctl");
        pEncode  = (fn_encode) dlsym(handle, "opus_encode");
        return pCreate && pDestroy && pCtl && pEncode;
    }
}

// ==================== Helpers: Pthread Lock, Monotonic Clock & Cached RS Matrix ====================

struct PthreadLock {
    pthread_mutex_t* m;
    PthreadLock(pthread_mutex_t* mu) : m(mu) { pthread_mutex_lock(m); }
    ~PthreadLock() { pthread_mutex_unlock(m); }
};

static inline int64_t monoNowUs() {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000000LL + (ts.tv_nsec / 1000LL);
}

static inline int clampInt(int v, int lo, int hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

// 48-slot Reed-Solomon GF(2^8) matrix cache: eliminates 100% of per-frame matrix inversions!
struct RsCache {
    static constexpr int SLOTS = 48;
    struct Entry {
        int ds = 0;
        int ps = 0;
        uint64_t lastUse = 0;
        reed_solomon* rs = nullptr;
    };
    Entry entries[SLOTS];
    uint64_t clock = 1;
    std::atomic<uint64_t> hits{0};
    std::atomic<uint64_t> misses{0};

    reed_solomon* get(int ds, int ps) {
        int victim = 0;
        uint64_t oldest = UINT64_MAX;
        for (int i = 0; i < SLOTS; i++) {
            if (entries[i].rs && entries[i].ds == ds && entries[i].ps == ps) {
                entries[i].lastUse = ++clock;
                hits.fetch_add(1, std::memory_order_relaxed);
                return entries[i].rs;
            }
            if (!entries[i].rs) {
                victim = i;
                oldest = 0;
            } else if (entries[i].lastUse < oldest) {
                oldest = entries[i].lastUse;
                victim = i;
            }
        }
        misses.fetch_add(1, std::memory_order_relaxed);
        if (entries[victim].rs) {
            reed_solomon_release(entries[victim].rs);
            entries[victim].rs = nullptr;
        }
        reed_solomon* created = reed_solomon_new(ds, ps);
        if (created) {
            entries[victim].ds = ds;
            entries[victim].ps = ps;
            entries[victim].lastUse = ++clock;
            entries[victim].rs = created;
        }
        return created;
    }

    void clear() {
        for (int i = 0; i < SLOTS; i++) {
            if (entries[i].rs) {
                reed_solomon_release(entries[i].rs);
                entries[i].rs = nullptr;
                entries[i].ds = 0;
                entries[i].ps = 0;
            }
        }
        hits.store(0);
        misses.store(0);
    }
};

// Decoupled 2-slot Video Frame Ring (MediaCodec never stalls waiting for FEC/crypto/UDP!)
struct VideoFrameSlot {
    uint8_t* data = nullptr;
    int capacity = 0;
    int length = 0;
    bool isIdr = false;
    int encLatencyTenthsMs = 0;
    bool ready = false;

    bool ensureCapacity(int cap) {
        if (capacity >= cap && data) return true;
        int nextCap = cap < (256 * 1024) ? (256 * 1024) : ((cap + 65535) & ~65535);
        auto* p = static_cast<uint8_t*>(realloc(data, static_cast<size_t>(nextCap)));
        if (!p) return false;
        data = p;
        capacity = nextCap;
        return true;
    }
};

// ==================== Global Streaming Engine State ====================

struct StreamEngine {
    JavaVM* jvm = nullptr;
    jobject cbObj = nullptr;
    jmethodID midOnIdr = nullptr;
    jmethodID midOnClientConn = nullptr;
    jmethodID midOnClientDisc = nullptr;

    std::atomic<bool> running{false};
    std::atomic<bool> videoPeerReady{false};
    std::atomic<bool> audioPeerReady{false};
    std::atomic<bool> controlConnected{false};

    int videoSock = -1;
    int audioSock = -1;
    ENetHost* controlHost = nullptr;
    ENetPeer* controlPeer = nullptr;

    struct sockaddr_in videoPeer{};
    struct sockaddr_in audioPeer{};
    pthread_mutex_t peerMu = PTHREAD_MUTEX_INITIALIZER;

    uint8_t aesKey[16]{};
    uint32_t avRiKeyId = 0;
    uint32_t encFlags = 0;
    uint32_t connectData = 0;
    uint8_t pingPayload[16]{};
    int packetSize = 1392;
    int fecPercentage = 20;
    int audioBitrate = 128000;

    // Zero-alloc video packetizer + cached RS + decoupled 2-slot async ring
    pthread_mutex_t ringMu = PTHREAD_MUTEX_INITIALIZER;
    pthread_cond_t ringCv = PTHREAD_COND_INITIALIZER;
    VideoFrameSlot ring[2];
    int ringReadIdx = 0;
    int ringWriteIdx = 0;
    int ringCount = 0;
    std::atomic<uint64_t> staleDroppedFrames{0};

    uint8_t* videoArena = nullptr;
    size_t videoArenaSize = 0;
    RsCache rsCache;
    uint16_t videoLowSeq = 1;
    uint32_t videoFrameIndex = 1;
    uint64_t videoGcmIvCounter = 1;
    int64_t videoEpochUs = 0;
    EVP_CIPHER_CTX* videoEncCtx = nullptr;
    std::atomic<uint64_t> videoFramesSent{0};
    std::atomic<uint64_t> videoBytesSent{0};
    std::atomic<uint64_t> packetizeUsTotal{0};

    // Audio streaming state (zero-copy DirectByteBuffer -> NEON Opus 5ms CBR + 4+2 RS-FEC)
    pthread_mutex_t audioMu = PTHREAD_MUTEX_INITIALIZER;
    OpusEncoder* opusEnc = nullptr;
    EVP_CIPHER_CTX* audioEncCtx = nullptr;
    reed_solomon* audioRs = nullptr;
    uint16_t audioSeq = 0;
    uint32_t audioTs = 0;
    uint8_t audioFecShards[6][1400]{};
    int audioFecLens[4]{};
    int audioFecCount = 0;
    uint16_t audioFecBaseSeq = 0;
    uint32_t audioFecBaseTs = 0;
    std::atomic<uint64_t> audioFramesSent{0};

    // Control ENet encryption state
    EVP_CIPHER_CTX* ctrlDecCtx = nullptr;
    EVP_CIPHER_CTX* ctrlEncCtx = nullptr;
    uint32_t ctrlOutSeq = 0;

    // Worker threads
    pthread_t videoSenderThread{};
    bool videoSenderStarted = false;
    pthread_t videoPingThread{};
    bool videoPingStarted = false;
    pthread_t audioPingThread{};
    bool audioPingStarted = false;
    pthread_t controlThread{};
    bool controlStarted = false;

    UinputEngine uinput;
};

static StreamEngine g_eng;
static pthread_once_t g_initOnce = PTHREAD_ONCE_INIT;

static void doGlobalInit() {
    enet_initialize();
    reed_solomon_init();
    crypto_dl::init();
    opus_dl::init();
}

static void ensureGlobalInit() {
    pthread_once(&g_initOnce, doGlobalInit);
}

static int createUdpServerSocket(int port, int sndBufBytes, int soPriority) {
    int fd = socket(AF_INET, SOCK_DGRAM, 0);
    if (fd < 0) return -1;
    int yes = 1;
    setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &yes, sizeof(yes));
    setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &sndBufBytes, sizeof(sndBufBytes));
    int rcv = 256 * 1024;
    setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &rcv, sizeof(rcv));
    int tos = 0xB8; // DSCP EF (46 << 2) -> WMM AC_VO/AC_VI
    setsockopt(fd, IPPROTO_IP, IP_TOS, &tos, sizeof(tos));
    setsockopt(fd, SOL_SOCKET, SO_PRIORITY, &soPriority, sizeof(soPriority));

    struct timeval tv;
    tv.tv_sec = 0;
    tv.tv_usec = 100000;
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));

    struct sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = INADDR_ANY;
    addr.sin_port = htons(static_cast<uint16_t>(port));
    if (bind(fd, reinterpret_cast<struct sockaddr*>(&addr), sizeof(addr)) < 0) {
        LOGE("bind UDP port %d failed: errno=%d", port, errno);
        close(fd);
        return -1;
    }
    return fd;
}

static void invokeJavaVoid(jmethodID mid) {
    if (!g_eng.jvm || !g_eng.cbObj || !mid) return;
    JNIEnv* env = nullptr;
    bool attached = false;
    if (g_eng.jvm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
        if (g_eng.jvm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
        attached = true;
    }
    env->CallVoidMethod(g_eng.cbObj, mid);
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (attached) g_eng.jvm->DetachCurrentThread();
}

static void invokeJavaString(jmethodID mid, const char* str) {
    if (!g_eng.jvm || !g_eng.cbObj || !mid) return;
    JNIEnv* env = nullptr;
    bool attached = false;
    if (g_eng.jvm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
        if (g_eng.jvm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
        attached = true;
    }
    jstring js = env->NewStringUTF(str ? str : "");
    env->CallVoidMethod(g_eng.cbObj, mid, js);
    env->DeleteLocalRef(js);
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (attached) g_eng.jvm->DetachCurrentThread();
}

// ==================== Async Zero-Alloc Video Packetizer + Cached NEON RS-FEC ====================

static void transmitVideoFrame(const uint8_t* frameData, int length, bool isIdr, int encLatencyTenthsMs) {
    if (!g_eng.videoPeerReady.load(std::memory_order_relaxed) || length <= 0) return;

    int64_t tStartUs = monoNowUs();
    struct sockaddr_in peerCopy{};
    {
        PthreadLock lk(&g_eng.peerMu);
        peerCopy = g_eng.videoPeer;
    }

    const int packetSize = g_eng.packetSize;
    const int blockSize = packetSize + 16;
    const int payloadPerPkt = blockSize - static_cast<int>(sizeof(VideoPacketRaw));
    const bool encVideo = (g_eng.encFlags & SS_ENC_VIDEO) != 0;
    const int prefixSize = encVideo ? static_cast<int>(sizeof(EncVideoHeader)) : 0;
    const int stride = prefixSize + blockSize;

    VideoShortFrameHeader sfh{};
    sfh.headerType = 0x01;
    sfh.frameProcessingLatency = static_cast<uint16_t>(clampInt(encLatencyTenthsMs, 0, 65535));
    sfh.frameType = isIdr ? 2 : 1;
    int totalStreamBytes = static_cast<int>(sizeof(VideoShortFrameHeader)) + length;
    int lastLen = totalStreamBytes % payloadPerPkt;
    if (lastLen == 0) lastLen = payloadPerPkt;
    sfh.lastPayloadLen = static_cast<uint16_t>(lastLen);

    int totalDataPkts = (totalStreamBytes + payloadPerPkt - 1) / payloadPerPkt;
    int fecPct = g_eng.fecPercentage;

    int maxDataPerBlock = (fecPct > 0) ? clampInt(255 * 100 / (100 + fecPct) - 2, 1, 200) : 255;
    int numBlocks = (totalDataPkts + maxDataPerBlock - 1) / maxDataPerBlock;
    if (numBlocks > 4) numBlocks = 4;
    if (numBlocks < 1) numBlocks = 1;
    int dataPerBlock = (totalDataPkts + numBlocks - 1) / numBlocks;

    int64_t elapsedUs = tStartUs - g_eng.videoEpochUs;
    if (elapsedUs < 0) elapsedUs = 0;
    uint32_t rtpTs = static_cast<uint32_t>((static_cast<uint64_t>(elapsedUs) * 90ULL) / 1000ULL);
    uint32_t frameIdx = g_eng.videoFrameIndex++;

    int totalSentBytes = 0;
    int streamByteCursor = 0;

    uint8_t* rsPtrs[256];
    struct mmsghdr msgs[256];
    struct iovec iovs[256];

    for (int b = 0; b < numBlocks; b++) {
        int remainPkts = totalDataPkts - b * dataPerBlock;
        int ds = (remainPkts < dataPerBlock) ? remainPkts : dataPerBlock;
        if (ds <= 0) break;

        int ps = 0;
        int effFecPct = 0;
        if (fecPct > 0) {
            ps = (ds * fecPct + 99) / 100;
            if (ps < 2) ps = 2;
            if (ds + ps > 255) ps = 255 - ds;
            if (ps < 0) ps = 0;
            effFecPct = (ps * 100) / (ds > 0 ? ds : 1);
            if (effFecPct > 255) effFecPct = 255;
        }
        int totalShards = ds + ps;
        uint16_t lowSeq = g_eng.videoLowSeq;

        size_t needBytes = static_cast<size_t>(totalShards) * static_cast<size_t>(stride);
        if (needBytes > g_eng.videoArenaSize || !g_eng.videoArena) break;
        uint8_t* buf = g_eng.videoArena;
        // Only zero the shards we actually touch (hot L2 cache!)
        memset(buf, 0, needBytes);
        memset(msgs, 0, sizeof(struct mmsghdr) * static_cast<size_t>(totalShards));

        for (int x = 0; x < totalShards; x++) {
            rsPtrs[x] = buf + static_cast<size_t>(x) * stride + prefixSize;
        }

        for (int x = 0; x < ds; x++) {
            auto* raw = reinterpret_cast<VideoPacketRaw*>(rsPtrs[x]);
            raw->packet.frameIndex = frameIdx;
            raw->packet.streamPacketIndex = (static_cast<uint32_t>(static_cast<uint16_t>(lowSeq + x))) << 8;
            raw->packet.multiFecFlags = 0x10;
            raw->packet.multiFecBlocks = static_cast<uint8_t>((b << 4) | ((numBlocks - 1) << 6));
            uint8_t fl = FLAG_CONTAINS_PIC_DATA;
            if (x == 0) fl |= FLAG_SOF;
            if (x == ds - 1) fl |= FLAG_EOF;
            raw->packet.flags = fl;

            uint8_t* dst = rsPtrs[x] + sizeof(VideoPacketRaw);
            int dstOff = 0;
            if (b == 0 && x == 0) {
                memcpy(dst, &sfh, sizeof(sfh));
                dstOff += static_cast<int>(sizeof(sfh));
            }
            int availInPkt = payloadPerPkt - dstOff;
            int remainFrame = length - streamByteCursor;
            int toCopy = (availInPkt < remainFrame) ? availInPkt : remainFrame;
            if (toCopy > 0) {
                memcpy(dst + dstOff, frameData + streamByteCursor, toCopy);
                streamByteCursor += toCopy;
            }
        }

        // Cached ARM64 NEON Reed-Solomon parity encode (0 matrix rebuilds!)
        if (ps > 0) {
            reed_solomon* rs = g_eng.rsCache.get(ds, ps);
            if (rs) {
                reed_solomon_encode(rs, rsPtrs, totalShards, blockSize);
            }
        }

        for (int x = 0; x < totalShards; x++) {
            auto* raw = reinterpret_cast<VideoPacketRaw*>(rsPtrs[x]);
            raw->rtp.header = 0x80 | FLAG_EXTENSION;
            raw->rtp.packetType = 0;
            raw->rtp.sequenceNumber = htons(static_cast<uint16_t>(lowSeq + x));
            raw->rtp.timestamp = htonl(rtpTs);
            raw->rtp.ssrc = 0;
            raw->packet.frameIndex = frameIdx;
            raw->packet.multiFecBlocks = static_cast<uint8_t>((b << 4) | ((numBlocks - 1) << 6));
            raw->packet.fecInfo = (static_cast<uint32_t>(x) << 12)
                                | (static_cast<uint32_t>(ds) << 22)
                                | (static_cast<uint32_t>(effFecPct) << 4);

            uint8_t* wirePtr = buf + static_cast<size_t>(x) * stride;
            size_t wireLen = blockSize;

            if (encVideo) {
                auto* encHdr = reinterpret_cast<EncVideoHeader*>(wirePtr);
                uint64_t ivCnt = g_eng.videoGcmIvCounter++;
                memset(encHdr->iv, 0, 12);
                memcpy(encHdr->iv, &ivCnt, 8);
                encHdr->iv[11] = 'V';
                encHdr->frameNumber = frameIdx;
                crypto_dl::gcmEncrypt(g_eng.videoEncCtx, g_eng.aesKey, encHdr->iv, 12,
                                      rsPtrs[x], blockSize, rsPtrs[x], encHdr->tag);
                wireLen = static_cast<size_t>(stride);
            }

            iovs[x].iov_base = wirePtr;
            iovs[x].iov_len  = wireLen;
            msgs[x].msg_hdr.msg_name = &peerCopy;
            msgs[x].msg_hdr.msg_namelen = sizeof(peerCopy);
            msgs[x].msg_hdr.msg_iov = &iovs[x];
            msgs[x].msg_hdr.msg_iovlen = 1;
            totalSentBytes += static_cast<int>(wireLen);
        }

        // Batched sendmmsg() with gentle 120us micro-pacing on large IDR bursts to prevent Wi-Fi TX drop!
        int sent = 0;
        while (sent < totalShards) {
            int rem = totalShards - sent;
            int batch = rem < 24 ? rem : 24;
            int rc = sendmmsg(g_eng.videoSock, &msgs[sent], batch, 0);
            if (rc <= 0) break;
            sent += rc;
            if (sent < totalShards && totalShards > 32) {
                struct timespec req = {0, 120000}; // 120 us inter-burst spacing
                nanosleep(&req, nullptr);
            }
        }

        g_eng.videoLowSeq = static_cast<uint16_t>(lowSeq + totalShards);
    }

    int64_t dtUs = monoNowUs() - tStartUs;
    g_eng.videoFramesSent.fetch_add(1, std::memory_order_relaxed);
    g_eng.videoBytesSent.fetch_add(static_cast<uint64_t>(totalSentBytes), std::memory_order_relaxed);
    g_eng.packetizeUsTotal.fetch_add(static_cast<uint64_t>(dtUs > 0 ? dtUs : 0), std::memory_order_relaxed);
}

static void* videoSenderLoopEntry(void*) {
    // Elevate native packetizer thread to urgent display priority on SM8635 prime/gold cores!
    setpriority(PRIO_PROCESS, 0, -16);
    LOGI("Async VideoSender thread started (priority=-16)");

    // Local scratch copy so ring lock is held for < 10us
    uint8_t* localFrame = nullptr;
    int localCap = 0;

    while (g_eng.running.load(std::memory_order_relaxed)) {
        int len = 0;
        bool isIdr = false;
        int latTenths = 0;

        pthread_mutex_lock(&g_eng.ringMu);
        while (g_eng.running.load(std::memory_order_relaxed) && g_eng.ringCount == 0) {
            pthread_cond_wait(&g_eng.ringCv, &g_eng.ringMu);
        }
        if (!g_eng.running.load(std::memory_order_relaxed)) {
            pthread_mutex_unlock(&g_eng.ringMu);
            break;
        }
        VideoFrameSlot& slot = g_eng.ring[g_eng.ringReadIdx];
        len = slot.length;
        isIdr = slot.isIdr;
        latTenths = slot.encLatencyTenthsMs;
        if (len > 0) {
            if (localCap < len) {
                int nc = len < (256 * 1024) ? (256 * 1024) : ((len + 65535) & ~65535);
                auto* np = static_cast<uint8_t*>(realloc(localFrame, static_cast<size_t>(nc)));
                if (np) { localFrame = np; localCap = nc; }
            }
            if (localFrame && localCap >= len) {
                memcpy(localFrame, slot.data, static_cast<size_t>(len));
            } else {
                len = 0;
            }
        }
        slot.ready = false;
        g_eng.ringReadIdx = (g_eng.ringReadIdx + 1) & 1;
        g_eng.ringCount--;
        pthread_mutex_unlock(&g_eng.ringMu);

        if (len > 0) {
            transmitVideoFrame(localFrame, len, isIdr, latTenths);
        }
    }
    if (localFrame) free(localFrame);
    LOGI("Async VideoSender thread exited");
    return nullptr;
}

// ==================== Ping Listeners & ENet Control ====================

static void* pingListenerEntry(void* arg) {
    bool isVideo = (arg != nullptr);
    int fd = isVideo ? g_eng.videoSock : g_eng.audioSock;
    uint8_t buf[128];
    while (g_eng.running.load(std::memory_order_relaxed)) {
        struct sockaddr_in from{};
        socklen_t fromLen = sizeof(from);
        ssize_t n = recvfrom(fd, buf, sizeof(buf), 0, reinterpret_cast<struct sockaddr*>(&from), &fromLen);
        if (n <= 0) continue;

        bool validPing = false;
        if (n >= 4 && memcmp(buf, "PING", 4) == 0) {
            validPing = true;
        } else if (n >= 16 && memcmp(buf, g_eng.pingPayload, 16) == 0) {
            validPing = true;
        }
        if (validPing) {
            PthreadLock lk(&g_eng.peerMu);
            bool first = isVideo ? !g_eng.videoPeerReady.load() : !g_eng.audioPeerReady.load();
            if (isVideo) {
                g_eng.videoPeer = from;
                g_eng.videoPeerReady.store(true);
            } else {
                g_eng.audioPeer = from;
                g_eng.audioPeerReady.store(true);
            }
            if (first) {
                char ipBuf[64];
                inet_ntop(AF_INET, &from.sin_addr, ipBuf, sizeof(ipBuf));
                LOGI("%s UDP peer locked: %s:%u", isVideo ? "Video" : "Audio", ipBuf, ntohs(from.sin_port));
                if (isVideo) invokeJavaVoid(g_eng.midOnIdr);
            }
        }
    }
    return nullptr;
}

static void handleInputPayload(const uint8_t* data, size_t len) {
    if (len < sizeof(NvInputHeader)) return;
    const auto* hdr = reinterpret_cast<const NvInputHeader*>(data);
    uint32_t magic = hdr->magic;

    switch (magic) {
        case 0x0000000Du:
        case 0x0000000Cu:
            if (len >= sizeof(NvMultiControllerPacket)) {
                const auto* mc = reinterpret_cast<const NvMultiControllerPacket*>(data);
                uint32_t btns = static_cast<uint32_t>(mc->buttonFlags) | (static_cast<uint32_t>(mc->buttonFlags2) << 16);
                g_eng.uinput.injectGamepad(btns, mc->leftTrigger, mc->rightTrigger,
                                           mc->leftStickX, mc->leftStickY,
                                           mc->rightStickX, mc->rightStickY);
            }
            break;
        case 0x0000000Au:
            if (len >= sizeof(NvControllerPacket)) {
                const auto* c = reinterpret_cast<const NvControllerPacket*>(data);
                g_eng.uinput.injectGamepad(c->buttonFlags, c->leftTrigger, c->rightTrigger,
                                           c->leftStickX, c->leftStickY,
                                           c->rightStickX, c->rightStickY);
            } else if (len >= sizeof(NvScrollPacket)) {
                const auto* sc = reinterpret_cast<const NvScrollPacket*>(data);
                int16_t amt = static_cast<int16_t>(ntohs(static_cast<uint16_t>(sc->scrollAmt1)));
                g_eng.uinput.injectMouseScroll(amt, false);
            }
            break;
        case 0x00000007u:
        case 0x00000006u:
            if (len >= sizeof(NvRelMousePacket)) {
                const auto* rm = reinterpret_cast<const NvRelMousePacket*>(data);
                int16_t dx = static_cast<int16_t>(ntohs(static_cast<uint16_t>(rm->deltaX)));
                int16_t dy = static_cast<int16_t>(ntohs(static_cast<uint16_t>(rm->deltaY)));
                g_eng.uinput.injectMouseRel(dx, dy);
            }
            break;
        case 0x00000005u:
            if (len >= sizeof(NvAbsMousePacket)) {
                const auto* am = reinterpret_cast<const NvAbsMousePacket*>(data);
                int16_t x = static_cast<int16_t>(ntohs(static_cast<uint16_t>(am->x)));
                int16_t y = static_cast<int16_t>(ntohs(static_cast<uint16_t>(am->y)));
                int16_t w = static_cast<int16_t>(ntohs(static_cast<uint16_t>(am->width)));
                int16_t h = static_cast<int16_t>(ntohs(static_cast<uint16_t>(am->height)));
                g_eng.uinput.injectMouseAbs(x, y, w, h);
            }
            break;
        case 0x00000008u:
            if (len >= sizeof(NvMouseButtonPacket)) {
                const auto* mb = reinterpret_cast<const NvMouseButtonPacket*>(data);
                g_eng.uinput.injectMouseButton(mb->button, true);
            }
            break;
        case 0x00000009u:
            if (len == sizeof(NvMouseButtonPacket)) {
                const auto* mb = reinterpret_cast<const NvMouseButtonPacket*>(data);
                g_eng.uinput.injectMouseButton(mb->button, false);
            } else if (len >= sizeof(NvScrollPacket)) {
                const auto* sc = reinterpret_cast<const NvScrollPacket*>(data);
                int16_t amt = static_cast<int16_t>(ntohs(static_cast<uint16_t>(sc->scrollAmt1)));
                g_eng.uinput.injectMouseScroll(amt, false);
            }
            break;
        case 0x55000001u:
            if (len >= sizeof(SsHscrollPacket)) {
                const auto* hs = reinterpret_cast<const SsHscrollPacket*>(data);
                int16_t amt = static_cast<int16_t>(ntohs(static_cast<uint16_t>(hs->scrollAmount)));
                g_eng.uinput.injectMouseScroll(amt, true);
            }
            break;
        case 0x00000003u:
        case 0x00000004u:
            if (len >= sizeof(NvKeyboardPacket)) {
                const auto* kp = reinterpret_cast<const NvKeyboardPacket*>(data);
                g_eng.uinput.injectKey(kp->keyCode, magic == 0x00000003u);
            }
            break;
        case 0x55000002u:
            if (len >= sizeof(SsTouchPacket)) {
                const auto* tp = reinterpret_cast<const SsTouchPacket*>(data);
                g_eng.uinput.injectTouch(tp->eventType, tp->pointerId, tp->x, tp->y);
            }
            break;
        default:
            break;
    }
}

static void handleControlCommand(uint16_t type, const uint8_t* payload, size_t payloadLen) {
    switch (type) {
        case 0x0302:
        case 0x0301:
        case 0x0305:
            invokeJavaVoid(g_eng.midOnIdr);
            break;
        case 0x0206:
        case 0x0207:
            handleInputPayload(payload, payloadLen);
            break;
        default:
            break;
    }
}

static void handleControlPacket(const uint8_t* data, size_t len) {
    if (len < 4) return;
    uint16_t hdrType;
    memcpy(&hdrType, data, 2);

    if (hdrType == 0x0001 && len >= sizeof(ControlEncryptedHeader) + 16 + sizeof(ControlHeaderV2)) {
        const auto* enc = reinterpret_cast<const ControlEncryptedHeader*>(data);
        size_t ctLen = enc->length - sizeof(enc->seq) - 16;
        if (sizeof(ControlEncryptedHeader) + 16 + ctLen > len) return;

        uint8_t iv[16]{};
        int ivLen = 16;
        if (g_eng.encFlags & SS_ENC_CONTROL_V2) {
            iv[0] = static_cast<uint8_t>(enc->seq & 0xFF);
            iv[1] = static_cast<uint8_t>((enc->seq >> 8) & 0xFF);
            iv[2] = static_cast<uint8_t>((enc->seq >> 16) & 0xFF);
            iv[3] = static_cast<uint8_t>((enc->seq >> 24) & 0xFF);
            iv[10] = 'C';
            iv[11] = 'C';
            ivLen = 12;
        } else {
            iv[0] = static_cast<uint8_t>(enc->seq & 0xFF);
            ivLen = 16;
        }

        uint8_t plain[2048];
        if (ctLen > sizeof(plain)) return;
        const uint8_t* tag = data + sizeof(ControlEncryptedHeader);
        const uint8_t* ct  = tag + 16;
        if (!crypto_dl::gcmDecrypt(g_eng.ctrlDecCtx, g_eng.aesKey, iv, ivLen, ct, static_cast<int>(ctLen), tag, plain)) {
            return;
        }
        if (ctLen >= sizeof(ControlHeaderV2)) {
            const auto* v2 = reinterpret_cast<const ControlHeaderV2*>(plain);
            size_t avail = ctLen - sizeof(ControlHeaderV2);
            size_t pLen = (v2->payloadLength < avail) ? v2->payloadLength : avail;
            handleControlCommand(v2->type, plain + sizeof(ControlHeaderV2), pLen);
        }
    } else if (hdrType == 0x0002 && len >= sizeof(ControlEncryptedHeaderJumbo) + 16 + 2) {
        const auto* enc = reinterpret_cast<const ControlEncryptedHeaderJumbo*>(data);
        size_t ctLen = enc->length - sizeof(enc->seq) - 16;
        if (sizeof(ControlEncryptedHeaderJumbo) + 16 + ctLen > len || ctLen > 65536) return;

        uint8_t iv[16]{};
        int ivLen = 16;
        if (g_eng.encFlags & SS_ENC_CONTROL_V2) {
            iv[0] = static_cast<uint8_t>(enc->seq & 0xFF);
            iv[1] = static_cast<uint8_t>((enc->seq >> 8) & 0xFF);
            iv[2] = static_cast<uint8_t>((enc->seq >> 16) & 0xFF);
            iv[3] = static_cast<uint8_t>((enc->seq >> 24) & 0xFF);
            iv[10] = 'C';
            iv[11] = 'C';
            ivLen = 12;
        } else {
            iv[0] = static_cast<uint8_t>(enc->seq & 0xFF);
            ivLen = 16;
        }
        auto* plain = static_cast<uint8_t*>(malloc(ctLen));
        if (!plain) return;
        const uint8_t* tag = data + sizeof(ControlEncryptedHeaderJumbo);
        const uint8_t* ct  = tag + 16;
        if (crypto_dl::gcmDecrypt(g_eng.ctrlDecCtx, g_eng.aesKey, iv, ivLen, ct, static_cast<int>(ctLen), tag, plain)) {
            if (ctLen >= 2) {
                uint16_t cType;
                memcpy(&cType, plain, 2);
                handleControlCommand(cType, plain + 2, ctLen - 2);
            }
        }
        free(plain);
    } else {
        const auto* v2 = reinterpret_cast<const ControlHeaderV2*>(data);
        size_t avail = len - sizeof(ControlHeaderV2);
        size_t pLen = (v2->payloadLength < avail) ? v2->payloadLength : avail;
        handleControlCommand(v2->type, data + sizeof(ControlHeaderV2), pLen);
    }
}

static void* controlLoopEntry(void*) {
    setpriority(PRIO_PROCESS, 0, -16);
    LOGI("ENet Control loop started (priority=-16)");
    ENetEvent ev;
    while (g_eng.running.load(std::memory_order_relaxed)) {
        if (!g_eng.controlHost) break;
        int rc = enet_host_service(g_eng.controlHost, &ev, 4); // 4ms poll for crisp sub-5ms input!
        if (rc <= 0) continue;

        if (ev.type == ENET_EVENT_TYPE_CONNECT) {
            char ipBuf[64] = {0};
            uint16_t peerPort = 0;
            if (ev.peer->address.address.ss_family == AF_INET) {
                const auto* sin = reinterpret_cast<const struct sockaddr_in*>(&ev.peer->address.address);
                inet_ntop(AF_INET, &sin->sin_addr, ipBuf, sizeof(ipBuf));
                peerPort = ntohs(sin->sin_port);
            }
            LOGI("ENet Control client CONNECTED: %s:%u (data=%u)", ipBuf, peerPort, ev.data);
            g_eng.controlPeer = ev.peer;
            g_eng.controlConnected.store(true);
            enet_peer_timeout(ev.peer, 0, 5000, 15000);
            g_eng.uinput.initAll();
            invokeJavaString(g_eng.midOnClientConn, ipBuf);
            invokeJavaVoid(g_eng.midOnIdr);
        } else if (ev.type == ENET_EVENT_TYPE_RECEIVE) {
            handleControlPacket(ev.packet->data, ev.packet->dataLength);
            enet_packet_destroy(ev.packet);
        } else if (ev.type == ENET_EVENT_TYPE_DISCONNECT) {
            LOGI("ENet Control client DISCONNECTED");
            g_eng.controlPeer = nullptr;
            g_eng.controlConnected.store(false);
            invokeJavaVoid(g_eng.midOnClientDisc);
        }
    }
    LOGI("ENet Control loop exited");
    return nullptr;
}

static void stopThreadsAndSockets() {
    g_eng.running.store(false);
    g_eng.videoPeerReady.store(false);
    g_eng.audioPeerReady.store(false);
    g_eng.controlConnected.store(false);

    pthread_mutex_lock(&g_eng.ringMu);
    pthread_cond_broadcast(&g_eng.ringCv);
    pthread_mutex_unlock(&g_eng.ringMu);

    if (g_eng.videoSenderStarted) {
        if (!pthread_equal(pthread_self(), g_eng.videoSenderThread)) pthread_join(g_eng.videoSenderThread, nullptr);
        g_eng.videoSenderStarted = false;
    }
    if (g_eng.videoPingStarted) {
        if (!pthread_equal(pthread_self(), g_eng.videoPingThread)) pthread_join(g_eng.videoPingThread, nullptr);
        g_eng.videoPingStarted = false;
    }
    if (g_eng.audioPingStarted) {
        if (!pthread_equal(pthread_self(), g_eng.audioPingThread)) pthread_join(g_eng.audioPingThread, nullptr);
        g_eng.audioPingStarted = false;
    }
    if (g_eng.controlStarted) {
        if (!pthread_equal(pthread_self(), g_eng.controlThread)) pthread_join(g_eng.controlThread, nullptr);
        g_eng.controlStarted = false;
    }

    if (g_eng.controlHost) {
        enet_host_destroy(g_eng.controlHost);
        g_eng.controlHost = nullptr;
        g_eng.controlPeer = nullptr;
    }
    if (g_eng.videoSock >= 0) { close(g_eng.videoSock); g_eng.videoSock = -1; }
    if (g_eng.audioSock >= 0) { close(g_eng.audioSock); g_eng.audioSock = -1; }
}

static int encodeAndSendAudioPcmPtr(const int16_t* pcm) {
    if (!g_eng.running.load(std::memory_order_relaxed) || !g_eng.audioPeerReady.load(std::memory_order_relaxed)) {
        return 0;
    }
    if (!g_eng.opusEnc || !pcm) return 0;

    struct sockaddr_in peerCopy{};
    {
        PthreadLock lk(&g_eng.peerMu);
        peerCopy = g_eng.audioPeer;
    }

    PthreadLock alk(&g_eng.audioMu);

    uint8_t opusBuf[512];
    int opusLen = opus_dl::pEncode(g_eng.opusEnc, pcm, 240, opusBuf, sizeof(opusBuf));
    if (opusLen <= 0) return 0;

    uint16_t seq = g_eng.audioSeq++;
    uint32_t ts  = g_eng.audioTs;
    g_eng.audioTs += 240;

    uint8_t pktBuf[sizeof(RtpPacket) + 600];
    auto* rtp = reinterpret_cast<RtpPacket*>(pktBuf);
    rtp->header = 0x80;
    rtp->packetType = 97;
    rtp->sequenceNumber = htons(seq);
    rtp->timestamp = htonl(ts);
    rtp->ssrc = 0;

    int payloadLen = opusLen;
    if (g_eng.encFlags & SS_ENC_AUDIO) {
        uint8_t iv[16]{};
        uint32_t ivBe = htonl(g_eng.avRiKeyId + static_cast<uint32_t>(seq));
        memcpy(iv, &ivBe, 4);
        payloadLen = crypto_dl::cbcEncrypt(g_eng.audioEncCtx, g_eng.aesKey, iv,
                                           opusBuf, opusLen, pktBuf + sizeof(RtpPacket));
        if (payloadLen <= 0) return 0;
    } else {
        memcpy(pktBuf + sizeof(RtpPacket), opusBuf, opusLen);
    }

    sendto(g_eng.audioSock, pktBuf, sizeof(RtpPacket) + payloadLen, 0,
           reinterpret_cast<struct sockaddr*>(&peerCopy), sizeof(peerCopy));

    int idx = g_eng.audioFecCount;
    if (idx == 0) {
        g_eng.audioFecBaseSeq = seq;
        g_eng.audioFecBaseTs  = ts;
    }
    memset(g_eng.audioFecShards[idx], 0, sizeof(g_eng.audioFecShards[idx]));
    memcpy(g_eng.audioFecShards[idx], pktBuf + sizeof(RtpPacket), payloadLen);
    g_eng.audioFecLens[idx] = payloadLen;
    g_eng.audioFecCount++;

    if (g_eng.audioFecCount == 4 && g_eng.audioRs) {
        int maxLen = 0;
        for (int i = 0; i < 4; i++) {
            if (g_eng.audioFecLens[i] > maxLen) maxLen = g_eng.audioFecLens[i];
        }
        uint8_t* ptrs[6];
        for (int i = 0; i < 6; i++) ptrs[i] = g_eng.audioFecShards[i];
        memset(g_eng.audioFecShards[4], 0, maxLen);
        memset(g_eng.audioFecShards[5], 0, maxLen);
        reed_solomon_encode(g_eng.audioRs, ptrs, 6, maxLen);

        for (int f = 0; f < 2; f++) {
            uint8_t fecPkt[sizeof(RtpPacket) + sizeof(AudioFecHeader) + 600];
            auto* frtp = reinterpret_cast<RtpPacket*>(fecPkt);
            frtp->header = 0x80;
            frtp->packetType = 127;
            frtp->sequenceNumber = htons(static_cast<uint16_t>(g_eng.audioFecBaseSeq + f));
            frtp->timestamp = htonl(0);
            frtp->ssrc = 0;

            auto* fhdr = reinterpret_cast<AudioFecHeader*>(fecPkt + sizeof(RtpPacket));
            fhdr->fecShardIndex = static_cast<uint8_t>(f);
            fhdr->payloadType = 97;
            fhdr->baseSequenceNumber = htons(g_eng.audioFecBaseSeq);
            fhdr->baseTimestamp = htonl(g_eng.audioFecBaseTs);
            fhdr->ssrc = 0;

            memcpy(fecPkt + sizeof(RtpPacket) + sizeof(AudioFecHeader), g_eng.audioFecShards[4 + f], maxLen);
            sendto(g_eng.audioSock, fecPkt, sizeof(RtpPacket) + sizeof(AudioFecHeader) + maxLen, 0,
                   reinterpret_cast<struct sockaddr*>(&peerCopy), sizeof(peerCopy));
        }
        g_eng.audioFecCount = 0;
    }

    g_eng.audioFramesSent.fetch_add(1, std::memory_order_relaxed);
    return payloadLen;
}

// ==================== JNI Interface ====================

extern "C" {

JNIEXPORT void JNICALL
Java_com_muyu_sunshine_daemon_NativeStreamEngine_nativeSetTouchResolution(JNIEnv*, jobject, jint w, jint h) {
    g_eng.uinput.setTouchResolution(w, h);
}

JNIEXPORT jboolean JNICALL
Java_com_muyu_sunshine_daemon_NativeStreamEngine_nativeStartSession(
        JNIEnv* env, jobject thiz,
        jint videoPort, jint audioPort, jint controlPort,
        jbyteArray aesKeyArr, jint avRiKeyId,
        jbyteArray pingPayloadArr, jint connectData,
        jint packetSize, jint fecPct, jint encFlags, jint audioBitrate) {
    ensureGlobalInit();

    if (g_eng.running.load() || g_eng.videoSenderStarted || g_eng.videoPingStarted || g_eng.controlStarted) {
        stopThreadsAndSockets();
    }

    env->GetJavaVM(&g_eng.jvm);
    if (g_eng.cbObj) env->DeleteGlobalRef(g_eng.cbObj);
    g_eng.cbObj = env->NewGlobalRef(thiz);
    jclass cls = env->GetObjectClass(thiz);
    g_eng.midOnIdr        = env->GetMethodID(cls, "onNativeIdrRequested", "()V");
    g_eng.midOnClientConn = env->GetMethodID(cls, "onNativeClientConnected", "(Ljava/lang/String;)V");
    g_eng.midOnClientDisc = env->GetMethodID(cls, "onNativeClientDisconnected", "()V");

    memset(g_eng.aesKey, 0, 16);
    if (aesKeyArr && env->GetArrayLength(aesKeyArr) >= 16) {
        env->GetByteArrayRegion(aesKeyArr, 0, 16, reinterpret_cast<jbyte*>(g_eng.aesKey));
    }
    memset(g_eng.pingPayload, 0, 16);
    if (pingPayloadArr && env->GetArrayLength(pingPayloadArr) >= 16) {
        env->GetByteArrayRegion(pingPayloadArr, 0, 16, reinterpret_cast<jbyte*>(g_eng.pingPayload));
    }

    g_eng.avRiKeyId     = static_cast<uint32_t>(avRiKeyId);
    g_eng.connectData   = static_cast<uint32_t>(connectData);
    g_eng.packetSize    = clampInt(static_cast<int>(packetSize), 512, 1392);
    g_eng.fecPercentage = clampInt(static_cast<int>(fecPct), 0, 50);
    g_eng.encFlags      = static_cast<uint32_t>(encFlags);
    g_eng.audioBitrate  = clampInt(static_cast<int>(audioBitrate), 64000, 512000);

    g_eng.videoPeerReady.store(false);
    g_eng.audioPeerReady.store(false);
    g_eng.controlConnected.store(false);
    g_eng.videoLowSeq = 1;
    g_eng.videoFrameIndex = 1;
    g_eng.videoGcmIvCounter = 1;
    g_eng.videoEpochUs = monoNowUs();
    g_eng.videoFramesSent.store(0);
    g_eng.videoBytesSent.store(0);
    g_eng.packetizeUsTotal.store(0);
    g_eng.staleDroppedFrames.store(0);
    g_eng.audioSeq = 0; // Strict 4-aligned for 4+2 Audio RS-FEC!
    g_eng.audioTs = 0;
    g_eng.audioFecCount = 0;
    g_eng.audioFramesSent.store(0);
    g_eng.ctrlOutSeq = 0;

    // Pre-allocate reusable 256-shard arena once per session (0 per-frame malloc!)
    size_t wantArena = 256ULL * (static_cast<size_t>(g_eng.packetSize) + 16 + sizeof(EncVideoHeader));
    if (g_eng.videoArenaSize < wantArena) {
        auto* na = static_cast<uint8_t*>(realloc(g_eng.videoArena, wantArena));
        if (!na) return JNI_FALSE;
        g_eng.videoArena = na;
        g_eng.videoArenaSize = wantArena;
    }
    g_eng.ringReadIdx = 0;
    g_eng.ringWriteIdx = 0;
    g_eng.ringCount = 0;
    g_eng.ring[0].ready = false;
    g_eng.ring[1].ready = false;

    if (!g_eng.videoEncCtx) g_eng.videoEncCtx = crypto_dl::pNew();
    if (!g_eng.audioEncCtx) g_eng.audioEncCtx = crypto_dl::pNew();
    if (!g_eng.ctrlDecCtx)  g_eng.ctrlDecCtx  = crypto_dl::pNew();
    if (!g_eng.ctrlEncCtx)  g_eng.ctrlEncCtx  = crypto_dl::pNew();

    if (g_eng.opusEnc) { opus_dl::pDestroy(g_eng.opusEnc); g_eng.opusEnc = nullptr; }
    if (opus_dl::pCreate) {
        int err = 0;
        g_eng.opusEnc = opus_dl::pCreate(48000, 2, opus_dl::OPUS_APP_RESTRICTED_LOWDELAY, &err);
        if (g_eng.opusEnc && err == 0) {
            opus_dl::pCtl(g_eng.opusEnc, opus_dl::OPUS_SET_BITRATE_REQ, g_eng.audioBitrate);
            opus_dl::pCtl(g_eng.opusEnc, opus_dl::OPUS_SET_VBR_REQ, 0); // Strict CBR for 4+2 Audio RS-FEC!
            opus_dl::pCtl(g_eng.opusEnc, opus_dl::OPUS_SET_COMPLEXITY_REQ, 5);
            opus_dl::pCtl(g_eng.opusEnc, opus_dl::OPUS_SET_INBAND_FEC_REQ, 1);
            opus_dl::pCtl(g_eng.opusEnc, opus_dl::OPUS_SET_PACKET_LOSS_PERC, 5);
        }
    }
    if (!g_eng.audioRs) {
        g_eng.audioRs = reed_solomon_new(4, 2);
    }

    // 8 MB Video TX buffer (SO_PRIORITY=6 AC_VI), 512 KB Audio TX buffer (SO_PRIORITY=7 AC_VO)
    g_eng.videoSock = createUdpServerSocket(videoPort, 8 * 1024 * 1024, 6);
    g_eng.audioSock = createUdpServerSocket(audioPort, 512 * 1024, 7);
    if (g_eng.videoSock < 0 || g_eng.audioSock < 0) {
        stopThreadsAndSockets();
        return JNI_FALSE;
    }

    ENetAddress ctrlAddr;
    memset(&ctrlAddr, 0, sizeof(ctrlAddr));
    struct sockaddr_in sin{};
    sin.sin_family = AF_INET;
    sin.sin_addr.s_addr = INADDR_ANY;
    sin.sin_port = htons(static_cast<uint16_t>(controlPort));
    memcpy(&ctrlAddr.address, &sin, sizeof(sin));
    ctrlAddr.addressLength = sizeof(sin);

    g_eng.controlHost = enet_host_create(AF_INET, &ctrlAddr, 2, 4, 0, 0);
    if (!g_eng.controlHost) {
        stopThreadsAndSockets();
        return JNI_FALSE;
    }

    g_eng.running.store(true);
    if (pthread_create(&g_eng.videoSenderThread, nullptr, videoSenderLoopEntry, nullptr) == 0) {
        g_eng.videoSenderStarted = true;
    }
    if (pthread_create(&g_eng.videoPingThread, nullptr, pingListenerEntry, reinterpret_cast<void*>(1)) == 0) {
        g_eng.videoPingStarted = true;
    }
    if (pthread_create(&g_eng.audioPingThread, nullptr, pingListenerEntry, nullptr) == 0) {
        g_eng.audioPingStarted = true;
    }
    if (pthread_create(&g_eng.controlThread, nullptr, controlLoopEntry, nullptr) == 0) {
        g_eng.controlStarted = true;
    }

    LOGI("NativeStreamEngine v1.1 started (zero-alloc arena + RS cache + async sender): v=%d a=%d c=%d pkt=%d fec=%d%% enc=0x%x",
         videoPort, audioPort, controlPort, g_eng.packetSize, g_eng.fecPercentage, g_eng.encFlags);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_muyu_sunshine_daemon_NativeStreamEngine_nativeStopSession(JNIEnv*, jobject) {
    stopThreadsAndSockets();
    g_eng.uinput.destroyAll();
    uint64_t vf = g_eng.videoFramesSent.load();
    uint64_t avgUs = vf > 0 ? (g_eng.packetizeUsTotal.load() / vf) : 0;
    LOGI("NativeStreamEngine stopped: videoFrames=%llu avgPacketize=%lluus rsCacheHits=%llu misses=%llu droppedStale=%llu audioFrames=%llu",
         static_cast<unsigned long long>(vf),
         static_cast<unsigned long long>(avgUs),
         static_cast<unsigned long long>(g_eng.rsCache.hits.load()),
         static_cast<unsigned long long>(g_eng.rsCache.misses.load()),
         static_cast<unsigned long long>(g_eng.staleDroppedFrames.load()),
         static_cast<unsigned long long>(g_eng.audioFramesSent.load()));
}

// Non-blocking enqueue into 2-slot async ring (< 0.02 ms so MediaCodec VPU NEVER stalls!)
JNIEXPORT jint JNICALL
Java_com_muyu_sunshine_daemon_NativeStreamEngine_nativeSendVideoFrame(
        JNIEnv* env, jobject,
        jobject directBuf, jint offset, jint length,
        jboolean isIdr, jint encLatencyTenthsMs) {
    if (!g_eng.running.load(std::memory_order_relaxed) || !g_eng.videoPeerReady.load(std::memory_order_relaxed)) {
        return 0;
    }
    if (!directBuf || length <= 0) return 0;
    auto* basePtr = static_cast<const uint8_t*>(env->GetDirectBufferAddress(directBuf));
    if (!basePtr) return 0;
    const uint8_t* frameData = basePtr + offset;

    pthread_mutex_lock(&g_eng.ringMu);
    int targetIdx;
    if (g_eng.ringCount >= 2) {
        // Ring full: overwrite the latest non-IDR slot so latency NEVER accumulates!
        int latestIdx = (g_eng.ringWriteIdx + 1) & 1;
        if (!g_eng.ring[latestIdx].isIdr) {
            targetIdx = latestIdx;
            g_eng.staleDroppedFrames.fetch_add(1, std::memory_order_relaxed);
        } else {
            // Rare case: both queued frames are IDRs -> drop oldest to keep newest IDR
            targetIdx = g_eng.ringReadIdx;
            g_eng.ringReadIdx = (g_eng.ringReadIdx + 1) & 1;
            g_eng.ringCount--;
            g_eng.staleDroppedFrames.fetch_add(1, std::memory_order_relaxed);
        }
    } else {
        targetIdx = g_eng.ringWriteIdx;
        g_eng.ringWriteIdx = (g_eng.ringWriteIdx + 1) & 1;
        g_eng.ringCount++;
    }

    VideoFrameSlot& slot = g_eng.ring[targetIdx];
    if (slot.ensureCapacity(length)) {
        memcpy(slot.data, frameData, static_cast<size_t>(length));
        slot.length = length;
        slot.isIdr = (isIdr == JNI_TRUE);
        slot.encLatencyTenthsMs = encLatencyTenthsMs;
        slot.ready = true;
        pthread_cond_signal(&g_eng.ringCv);
    }
    pthread_mutex_unlock(&g_eng.ringMu);
    return length;
}

JNIEXPORT jint JNICALL
Java_com_muyu_sunshine_daemon_NativeStreamEngine_nativeSendAudioDirect(
        JNIEnv* env, jobject, jobject directBuf, jint byteLen) {
    if (!directBuf || byteLen < 960) return 0;
    auto* pcm = static_cast<const int16_t*>(env->GetDirectBufferAddress(directBuf));
    return encodeAndSendAudioPcmPtr(pcm);
}

JNIEXPORT jint JNICALL
Java_com_muyu_sunshine_daemon_NativeStreamEngine_nativeSendAudioPcm(
        JNIEnv* env, jobject, jbyteArray pcmArr, jint offset, jint byteLen) {
    if (!pcmArr || byteLen < 960) return 0;
    int16_t pcm[480];
    env->GetByteArrayRegion(pcmArr, offset, 960, reinterpret_cast<jbyte*>(pcm));
    return encodeAndSendAudioPcmPtr(pcm);
}

JNIEXPORT jlongArray JNICALL
Java_com_muyu_sunshine_daemon_NativeStreamEngine_nativeGetStats(JNIEnv* env, jobject) {
    uint64_t vf = g_eng.videoFramesSent.load(std::memory_order_relaxed);
    uint64_t avgUs = vf > 0 ? (g_eng.packetizeUsTotal.load(std::memory_order_relaxed) / vf) : 0;
    jlong stats[6] = {
        static_cast<jlong>(vf),
        static_cast<jlong>(g_eng.videoBytesSent.load(std::memory_order_relaxed)),
        static_cast<jlong>(g_eng.audioFramesSent.load(std::memory_order_relaxed)),
        static_cast<jlong>((g_eng.controlConnected.load() ? 1 : 0) |
                           (g_eng.videoPeerReady.load() ? 2 : 0) |
                           (g_eng.audioPeerReady.load() ? 4 : 0)),
        static_cast<jlong>(avgUs),
        static_cast<jlong>(g_eng.rsCache.hits.load(std::memory_order_relaxed))
    };
    jlongArray arr = env->NewLongArray(6);
    env->SetLongArrayRegion(arr, 0, 6, stats);
    return arr;
}

} // extern "C"
