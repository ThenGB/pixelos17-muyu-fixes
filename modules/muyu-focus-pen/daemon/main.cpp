#include <arpa/inet.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <linux/netlink.h>
#include <linux/uinput.h>
#include <netinet/in.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <time.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <mutex>
#include <string>
#include <vector>

#include <android/log.h>

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  "MuyuFocusPen", __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  "MuyuFocusPen", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "MuyuFocusPen", __VA_ARGS__)

namespace {

static constexpr const char *kConfigDir   = "/data/adb/muyu_focus_pen";
static constexpr const char *kConfigFile  = "/data/adb/muyu_focus_pen/config.json";
static constexpr const char *kStateFile   = "/data/adb/muyu_focus_pen/state.json";
static constexpr const char *kLastSocFile = "/data/adb/muyu_focus_pen/last_soc";
static constexpr const char *kCapFile     = "/data/adb/muyu_focus_pen/cap.png";
static constexpr int kHttpPort            = 47624;
static constexpr int kOsdUdpPort          = 47623;

struct PenConfig {
    // HyperOS Official Focus Pen Defaults (fully customizable!)
    std::string holdMode        = "laser";              // "laser", "spotlight", "highlighter", "mouse"
    std::string focusShort      = "shutter_or_pulse";   // Camera shutter in Camera, pulse elsewhere (never randomly changes mode!)
    std::string focusDouble     = "clear_ink";          // Clear ink in Highlighter mode (never randomly flips mode!)
    std::string upperShort      = "page_up";            // Secondary short: Prev Slide / Color Switch
    std::string upperLong       = "partial_screenshot"; // Secondary hold: HyperOS Partial Screenshot
    std::string lowerShort      = "page_down";          // Primary short: Next Slide / Brush Switch
    std::string lowerLong       = "quick_note";         // Primary hold: Quick Note / Writing Canvas
    std::string quickNotePkg    = "";                   // Optional custom notes/drawing app package
    std::string laserColor      = "#FF3B30";            // HyperOS Red
    float pointerSpeed          = 1.35f;                // 0.5 .. 2.5
    float pointerSize           = 1.0f;                 // 0.6 .. 1.8
    int spotlightRadius         = 135;                  // 80 .. 220 dp
    // Smart Charging Protection (prevent overcharge!)
    bool smartCharging          = true;
    int chargeStopPct           = 80;                   // Stop charging at 60..95%
    int chargeStartPct          = 50;                   // Resume charging below 20..75%
    // UI & Notifications
    bool showPenOsd             = true;
    bool hideStatusBarNotif     = true;
    int configSchema            = 2;
};

struct PenState {
    bool docked             = true;
    bool reversed           = false;
    bool charging           = false;
    bool smartChargePaused  = false;
    bool smartProbeActive   = false;
    bool wirelessSocFresh   = false;
    bool dfuPowerBoost      = false;
    int soc                 = -1;
    int bleSoc              = -1;
    int txSs                = 0;
    int txVout              = 0;
    int chgState            = 0;
    int placeErr            = 0;
    int64_t smartProbeStartMs = 0;
    int64_t smartLastProbeMs  = 0;
    int64_t lastDockNormalMs  = 0;
    bool btConnected        = false;
    std::string mac         = "";
    std::string fwVersion   = "";
    std::string hwVersion   = "";
    std::string manufacturer= "Xiaomi";
    bool dfuMode            = false;
};

static std::mutex gMutex;
static PenConfig gCfg;
static PenState gState;
static std::atomic<bool> gRunning{true};
static int gUdpSock = -1;

static int64_t nowMs() {
    struct timespec ts {};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000LL + (int64_t)(ts.tv_nsec / 1000000LL);
}

static std::string readFileTrim(const char *path) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return "";
    char buf[512] = {0};
    ssize_t n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    if (n <= 0) return "";
    std::string s(buf, (size_t)n);
    while (!s.empty() && (s.back() == '\n' || s.back() == '\r' || s.back() == ' ' || s.back() == '\t')) {
        s.pop_back();
    }
    return s;
}

static int readIntSysfs(const char *path, int fallback) {
    std::string s = readFileTrim(path);
    if (s.empty()) return fallback;
    char *end = nullptr;
    long v = strtol(s.c_str(), &end, 10);
    if (end == s.c_str()) return fallback;
    return (int)v;
}

static bool writeSysfsStr(const char *path, const char *val) {
    int fd = open(path, O_WRONLY | O_CLOEXEC);
    if (fd < 0) return false;
    ssize_t w = write(fd, val, strlen(val));
    close(fd);
    return w > 0;
}

static void runCmdBg(const std::string &cmd) {
    pid_t pid = fork();
    if (pid == 0) {
        int devnull = open("/dev/null", O_RDWR);
        if (devnull >= 0) {
            dup2(devnull, STDIN_FILENO);
            dup2(devnull, STDOUT_FILENO);
            dup2(devnull, STDERR_FILENO);
            if (devnull > 2) close(devnull);
        }
        execl("/system/bin/sh", "sh", "-c", cmd.c_str(), (char *)nullptr);
        _exit(127);
    }
}

static std::string runCmdCapture(const char *cmd) {
    FILE *fp = popen(cmd, "r");
    if (!fp) return "";
    char buf[256];
    std::string out;
    while (fgets(buf, sizeof(buf), fp) != nullptr) {
        out += buf;
        if (out.size() > 1024) break;
    }
    pclose(fp);
    while (!out.empty() && (out.back() == '\n' || out.back() == '\r' || out.back() == ' ')) {
        out.pop_back();
    }
    return out;
}

static void sendUdpToOsd(const std::string &msg) {
    if (gUdpSock < 0) {
        gUdpSock = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    }
    if (gUdpSock < 0) return;
    struct sockaddr_in addr {};
    addr.sin_family = AF_INET;
    addr.sin_port = htons(kOsdUdpPort);
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    sendto(gUdpSock, msg.data(), msg.size(), MSG_DONTWAIT,
           (struct sockaddr *)&addr, sizeof(addr));
}

static std::string jsonEscape(const std::string &in) {
    std::string out;
    out.reserve(in.size() + 8);
    for (char c : in) {
        if (c == '"' || c == '\\') out.push_back('\\');
        if ((unsigned char)c >= 0x20) out.push_back(c);
    }
    return out;
}

static std::string extractJsonString(const std::string &json, const char *key, const std::string &def) {
    std::string needle = std::string("\"") + key + "\"";
    size_t pos = json.find(needle);
    if (pos == std::string::npos) return def;
    pos = json.find(':', pos + needle.size());
    if (pos == std::string::npos) return def;
    size_t q1 = json.find('"', pos + 1);
    if (q1 == std::string::npos) return def;
    size_t q2 = json.find('"', q1 + 1);
    if (q2 == std::string::npos) return def;
    return json.substr(q1 + 1, q2 - q1 - 1);
}

static float extractJsonFloat(const std::string &json, const char *key, float def) {
    std::string needle = std::string("\"") + key + "\"";
    size_t pos = json.find(needle);
    if (pos == std::string::npos) return def;
    pos = json.find(':', pos + needle.size());
    if (pos == std::string::npos) return def;
    const char *p = json.c_str() + pos + 1;
    while (*p == ' ' || *p == '\t') ++p;
    char *end = nullptr;
    float v = strtof(p, &end);
    return (end != p) ? v : def;
}

static int extractJsonInt(const std::string &json, const char *key, int def) {
    return (int)std::lround(extractJsonFloat(json, key, (float)def));
}

static bool extractJsonBool(const std::string &json, const char *key, bool def) {
    std::string needle = std::string("\"") + key + "\"";
    size_t pos = json.find(needle);
    if (pos == std::string::npos) return def;
    pos = json.find(':', pos + needle.size());
    if (pos == std::string::npos) return def;
    size_t p = pos + 1;
    while (p < json.size() && (json[p] == ' ' || json[p] == '\t')) ++p;
    if (json.compare(p, 4, "true") == 0) return true;
    if (json.compare(p, 5, "false") == 0) return false;
    return def;
}

static void saveLastSoc(int soc) {
    if (soc < 0 || soc > 100) return;
    mkdir(kConfigDir, 0755);
    FILE *f = fopen(kLastSocFile, "wb");
    if (f) {
        fprintf(f, "%d\n", soc);
        fclose(f);
        chmod(kLastSocFile, 0644);
    }
}

static int effectiveSocLocked() {
    if (gState.docked && !gState.reversed && !gState.smartChargePaused && gState.wirelessSocFresh
        && gState.soc >= 0 && gState.soc <= 100) {
        return gState.soc;
    }
    if (gState.bleSoc >= 0 && gState.bleSoc <= 100) return gState.bleSoc;
    if (gState.soc >= 0 && gState.soc <= 100) return gState.soc;
    return -1;
}

static void clampSmartChargeThresholdsLocked() {
    gCfg.chargeStopPct = std::max(60, std::min(95, gCfg.chargeStopPct));
    gCfg.chargeStartPct = std::max(20, std::min(gCfg.chargeStopPct - 5, gCfg.chargeStartPct));
}

static std::string buildConfigJsonLocked() {
    char buf[2048];
    snprintf(buf, sizeof(buf),
             "{\n"
             "  \"holdMode\": \"%s\",\n"
             "  \"focusShort\": \"%s\",\n"
             "  \"focusDouble\": \"%s\",\n"
             "  \"upperShort\": \"%s\",\n"
             "  \"upperLong\": \"%s\",\n"
             "  \"lowerShort\": \"%s\",\n"
             "  \"lowerLong\": \"%s\",\n"
             "  \"quickNotePkg\": \"%s\",\n"
             "  \"laserColor\": \"%s\",\n"
             "  \"pointerSpeed\": %.2f,\n"
             "  \"pointerSize\": %.2f,\n"
             "  \"spotlightRadius\": %d,\n"
             "  \"smartCharging\": %s,\n"
             "  \"chargeStopPct\": %d,\n"
             "  \"chargeStartPct\": %d,\n"
             "  \"showPenOsd\": %s,\n"
             "  \"hideStatusBarNotif\": %s,\n"
             "  \"configSchema\": %d\n"
             "}\n",
             jsonEscape(gCfg.holdMode).c_str(),
             jsonEscape(gCfg.focusShort).c_str(),
             jsonEscape(gCfg.focusDouble).c_str(),
             jsonEscape(gCfg.upperShort).c_str(),
             jsonEscape(gCfg.upperLong).c_str(),
             jsonEscape(gCfg.lowerShort).c_str(),
             jsonEscape(gCfg.lowerLong).c_str(),
             jsonEscape(gCfg.quickNotePkg).c_str(),
             jsonEscape(gCfg.laserColor).c_str(),
             gCfg.pointerSpeed,
             gCfg.pointerSize,
             gCfg.spotlightRadius,
             gCfg.smartCharging ? "true" : "false",
             gCfg.chargeStopPct,
             gCfg.chargeStartPct,
             gCfg.showPenOsd ? "true" : "false",
             gCfg.hideStatusBarNotif ? "true" : "false",
             gCfg.configSchema);
    return std::string(buf);
}

static void saveConfigLocked() {
    mkdir(kConfigDir, 0755);
    std::string js = buildConfigJsonLocked();
    FILE *f = fopen(kConfigFile, "wb");
    if (f) {
        fwrite(js.data(), 1, js.size(), f);
        fclose(f);
        chmod(kConfigFile, 0644);
    }
}

static void loadConfig() {
    std::lock_guard<std::mutex> lk(gMutex);
    std::string raw = readFileTrim(kConfigFile);
    if (!raw.empty()) {
        gCfg.holdMode           = extractJsonString(raw, "holdMode", gCfg.holdMode);
        gCfg.focusShort         = extractJsonString(raw, "focusShort", gCfg.focusShort);
        gCfg.focusDouble        = extractJsonString(raw, "focusDouble", gCfg.focusDouble);
        gCfg.upperShort         = extractJsonString(raw, "upperShort", gCfg.upperShort);
        gCfg.upperLong          = extractJsonString(raw, "upperLong", gCfg.upperLong);
        gCfg.lowerShort         = extractJsonString(raw, "lowerShort", gCfg.lowerShort);
        gCfg.lowerLong          = extractJsonString(raw, "lowerLong", gCfg.lowerLong);
        gCfg.quickNotePkg       = extractJsonString(raw, "quickNotePkg", gCfg.quickNotePkg);
        gCfg.laserColor         = extractJsonString(raw, "laserColor", gCfg.laserColor);
        gCfg.pointerSpeed       = std::max(0.4f, std::min(3.0f, extractJsonFloat(raw, "pointerSpeed", gCfg.pointerSpeed)));
        gCfg.pointerSize        = std::max(0.5f, std::min(2.0f, extractJsonFloat(raw, "pointerSize", gCfg.pointerSize)));
        gCfg.spotlightRadius    = std::max(70, std::min(240, extractJsonInt(raw, "spotlightRadius", gCfg.spotlightRadius)));
        gCfg.smartCharging      = extractJsonBool(raw, "smartCharging", gCfg.smartCharging);
        gCfg.chargeStopPct      = extractJsonInt(raw, "chargeStopPct", gCfg.chargeStopPct);
        gCfg.chargeStartPct     = extractJsonInt(raw, "chargeStartPct", gCfg.chargeStartPct);
        gCfg.showPenOsd         = extractJsonBool(raw, "showPenOsd", gCfg.showPenOsd);
        gCfg.hideStatusBarNotif = extractJsonBool(raw, "hideStatusBarNotif", gCfg.hideStatusBarNotif);
        int schema = extractJsonInt(raw, "configSchema", 1);
        if (schema < 2) {
            // Migrate v1.1.0 defaults that caused accidental mode flips to stable v1.1.1 defaults
            if (gCfg.focusShort == "smart_focus") gCfg.focusShort = "shutter_or_pulse";
            if (gCfg.focusDouble == "clear_or_spotlight") gCfg.focusDouble = "clear_ink";
            gCfg.configSchema = 2;
        }
        clampSmartChargeThresholdsLocked();
    }
    saveConfigLocked();
}

static std::string buildStatusJsonLocked() {
    char buf[3072];
    int effSoc = effectiveSocLocked();
    snprintf(buf, sizeof(buf),
             "{\"ok\":true,\"docked\":%s,\"reversed\":%s,\"charging\":%s,\"smartChargePaused\":%s,"
             "\"dfuPowerBoost\":%s,\"soc\":%d,\"bleSoc\":%d,\"txSs\":%d,"
             "\"chgState\":%d,\"placeErr\":%d,\"btConnected\":%s,\"mac\":\"%s\","
             "\"fwVersion\":\"%s\",\"hwVersion\":\"%s\",\"manufacturer\":\"%s\","
             "\"dfuMode\":%s,\"adaptive144Hz\":true,\"config\":%s}",
             gState.docked ? "true" : "false",
             gState.reversed ? "true" : "false",
             gState.charging ? "true" : "false",
             gState.smartChargePaused ? "true" : "false",
             gState.dfuPowerBoost ? "true" : "false",
             effSoc,
             gState.bleSoc,
             gState.txSs,
             gState.chgState,
             gState.placeErr,
             gState.btConnected ? "true" : "false",
             jsonEscape(gState.mac).c_str(),
             jsonEscape(gState.fwVersion).c_str(),
             jsonEscape(gState.hwVersion).c_str(),
             jsonEscape(gState.manufacturer).c_str(),
             gState.dfuMode ? "true" : "false",
             buildConfigJsonLocked().c_str());
    return std::string(buf);
}

static void writeStateFileAndNotify() {
    std::string js;
    {
        std::lock_guard<std::mutex> lk(gMutex);
        mkdir(kConfigDir, 0755);
        js = buildStatusJsonLocked();
    }
    FILE *f = fopen(kStateFile, "wb");
    if (f) {
        fwrite(js.data(), 1, js.size(), f);
        fclose(f);
        chmod(kStateFile, 0644);
    }
    runCmdBg("am broadcast -a com.muyu.focuspen.STATE_CHANGED -p com.muyu.focuspen");
}

static void pushPenOsdEvent(const char *evType, const std::string &subtitle) {
    int soc = -1;
    bool charging = false, docked = false;
    int placeErr = 0;
    bool showOsd = true;
    {
        std::lock_guard<std::mutex> lk(gMutex);
        soc = effectiveSocLocked();
        charging = gState.charging && !gState.smartChargePaused;
        docked = gState.docked;
        placeErr = gState.placeErr;
        showOsd = gCfg.showPenOsd;
    }
    if (!showOsd && strcmp(evType, "mode") != 0 && strcmp(evType, "preview") != 0) return;
    char pkt[256];
    snprintf(pkt, sizeof(pkt), "O|%s|%d|%d|%d|%d|%s",
             evType, soc, charging ? 1 : 0, docked ? 1 : 0, placeErr, subtitle.c_str());
    sendUdpToOsd(pkt);
}

static void applyStatusBarNotifPolicy() {
    bool hide = true;
    {
        std::lock_guard<std::mutex> lk(gMutex);
        hide = gCfg.hideStatusBarNotif;
    }
    sendUdpToOsd(hide ? "N|hide" : "N|show");
}

// =========================================================================
// SMART CHARGING CONTROLLER (Hardware PMIC Reverse TX Hysteresis + Wake-Probe)
// =========================================================================
static constexpr int64_t kSmartHandshakeGraceMs = 8000;            // Wait >=8s after TX enable for fresh Qi SoC
static constexpr int64_t kSmartProbeTimeoutMs   = 22000;           // Fail-safe: keep charging if no fresh SoC in 22s
static constexpr int64_t kSmartProbeIntervalMs  = 30LL * 60 * 1000;// Re-check pen SoC every 30 min while paused

static void enablePenWirelessTx() {
    // Always restore wireless_boost_en=1 first in case a previous version or state left it disabled
    writeSysfsStr("/sys/class/qcom-battery/wireless_boost_en", "1");
    writeSysfsStr("/sys/class/qcom-battery/reverse_chg_mode", "1");
}

static void pausePenWirelessTx() {
    // Pause ONLY via reverse_chg_mode=0 (verified to drop tx_vout=0/tx_iout=0 cleanly and resume cleanly).
    // Never write wireless_boost_en=0, which can leave the wireless boost regulator stuck off.
    writeSysfsStr("/sys/class/qcom-battery/reverse_chg_mode", "0");
}

static void applySmartChargingPolicy(bool emitOsdOnPause) {
    bool enabled = true, docked = false, reversed = false;
    bool wasPaused = false, probeActive = false, wirelessFresh = false, dfuBoost = false;
    int soc = -1, bleSoc = -1, txVout = 0, stopPct = 80, startPct = 50;
    int64_t probeStartMs = 0, lastProbeMs = 0, lastDockNormalMs = 0;
    int64_t tNow = nowMs();

    {
        std::lock_guard<std::mutex> lk(gMutex);
        enabled          = gCfg.smartCharging;
        stopPct          = gCfg.chargeStopPct;
        startPct         = gCfg.chargeStartPct;
        docked           = gState.docked;
        reversed         = gState.reversed;
        wasPaused        = gState.smartChargePaused;
        probeActive      = gState.smartProbeActive;
        wirelessFresh    = gState.wirelessSocFresh;
        dfuBoost         = gState.dfuPowerBoost;
        soc              = gState.soc;
        bleSoc           = gState.bleSoc;
        txVout           = gState.txVout;
        probeStartMs     = gState.smartProbeStartMs;
        lastProbeMs      = gState.smartLastProbeMs;
        lastDockNormalMs = gState.lastDockNormalMs;
    }

    // Detached or reversed orientation: never force reverse TX; reset pause/probe state cleanly
    if (!docked || reversed) {
        if (wasPaused || probeActive || wirelessFresh) {
            std::lock_guard<std::mutex> lk(gMutex);
            gState.smartChargePaused = false;
            gState.smartProbeActive  = false;
            gState.wirelessSocFresh  = false;
        }
        return;
    }

    // Smart Charging disabled or DFU power boost active: ensure wireless TX is enabled
    if (!enabled || dfuBoost) {
        if (wasPaused || probeActive || txVout == 0) {
            enablePenWirelessTx();
        }
        if (wasPaused || probeActive) {
            std::lock_guard<std::mutex> lk(gMutex);
            gState.smartChargePaused = false;
            gState.smartProbeActive  = false;
            LOGI("Smart Charging: RESUMED charging (enabled=%d, dfu=%d)", enabled, dfuBoost);
        }
        return;
    }

    // Case A: Currently paused (no active wake-probe)
    if (wasPaused && !probeActive) {
        // If BLE reported a fresh SoC <= startPct, resume immediately
        if (bleSoc >= 0 && bleSoc <= startPct) {
            enablePenWirelessTx();
            {
                std::lock_guard<std::mutex> lk(gMutex);
                gState.smartChargePaused = false;
                gState.smartProbeActive  = false;
                gState.wirelessSocFresh  = false;
                gState.lastDockNormalMs  = tNow;
            }
            LOGI("Smart Charging: RESUMED via BLE SoC=%d%% (start<=%d%%)", bleSoc, startPct);
            return;
        }
        // Periodic wake-probe every 30 min so self-discharging docked pen is never starved to 0%
        if (lastProbeMs > 0 && (tNow - lastProbeMs) >= kSmartProbeIntervalMs) {
            enablePenWirelessTx();
            {
                std::lock_guard<std::mutex> lk(gMutex);
                gState.smartProbeActive  = true;
                gState.smartProbeStartMs = tNow;
                gState.wirelessSocFresh  = false;
            }
            LOGI("Smart Charging: starting periodic SoC wake-probe (interval=%lldm)",
                 (long long)(kSmartProbeIntervalMs / 60000LL));
            return;
        }
        // Keep paused (only re-assert if TX unexpectedly came back up)
        if (txVout > 0) {
            pausePenWirelessTx();
        }
        return;
    }

    // Case B: Wake-probe in progress while docked & previously paused
    if (probeActive) {
        int64_t elapsed = tNow - probeStartMs;
        if (elapsed < kSmartHandshakeGraceMs) {
            // Still waiting for Qi handshake (~5-7s) to report fresh pen_soc
            return;
        }
        if (wirelessFresh && txVout > 0 && soc >= 0 && soc <= 100) {
            if (soc <= startPct) {
                {
                    std::lock_guard<std::mutex> lk(gMutex);
                    gState.smartProbeActive  = false;
                    gState.smartChargePaused = false;
                    gState.smartLastProbeMs  = tNow;
                    gState.lastDockNormalMs  = tNow;
                }
                LOGI("Smart Charging: wake-probe read %d%% <= %d%% -> RESUMED charging", soc, startPct);
            } else {
                pausePenWirelessTx();
                {
                    std::lock_guard<std::mutex> lk(gMutex);
                    gState.smartProbeActive  = false;
                    gState.smartChargePaused = true;
                    gState.charging          = false;
                    gState.smartLastProbeMs  = tNow;
                }
                LOGI("Smart Charging: wake-probe read %d%% > %d%% -> staying paused", soc, startPct);
            }
            return;
        }
        if (elapsed >= kSmartProbeTimeoutMs) {
            // Fail-safe: pen did not report SoC in 22s (possibly deeply discharged) -> leave charging ON!
            {
                std::lock_guard<std::mutex> lk(gMutex);
                gState.smartProbeActive  = false;
                gState.smartChargePaused = false;
                gState.smartLastProbeMs  = tNow;
                gState.lastDockNormalMs  = tNow;
            }
            LOGW("Smart Charging: wake-probe timed out without fresh SoC -> fail-safe RESUME charging");
        }
        return;
    }

    // Case C: Actively charging while docked normally
    // Require handshake grace + fresh Qi SoC (or BLE SoC) before pausing so stale SoC never blocks charging
    int64_t sinceDock = (lastDockNormalMs > 0) ? (tNow - lastDockNormalMs) : kSmartHandshakeGraceMs;
    bool freshLiveStop = (sinceDock >= kSmartHandshakeGraceMs && wirelessFresh && txVout > 0 && soc >= stopPct && soc <= 100);
    bool freshBleStop  = (sinceDock >= kSmartHandshakeGraceMs && bleSoc >= stopPct && bleSoc <= 100);

    if (freshLiveStop || freshBleStop) {
        int reportSoc = freshLiveStop ? soc : bleSoc;
        pausePenWirelessTx();
        {
            std::lock_guard<std::mutex> lk(gMutex);
            gState.smartChargePaused = true;
            gState.charging          = false;
            gState.smartLastProbeMs  = tNow;
        }
        LOGI("Smart Charging: PAUSED pen wireless TX at %d%% (stop=%d%%, resume<=%d%%)", reportSoc, stopPct, startPct);
        if (emitOsdOnPause) {
            char sub[64];
            snprintf(sub, sizeof(sub), "Smart Charge • Paused %d%%", reportSoc);
            pushPenOsdEvent("attach", sub);
        }
    }
}

static bool hasPenInputDevice() {
    std::string devs = readFileTrim("/proc/bus/input/devices");
    return devs.find("Xiaomi Focus Pen") != std::string::npos;
}

static void readInitialSysfsState() {
    int cachedSoc = readIntSysfs(kLastSocFile, -1);
    int hall3 = readIntSysfs("/sys/class/qcom-battery/pen_hall3", 1);
    int hall4 = readIntSysfs("/sys/class/qcom-battery/pen_hall4", 1);
    int soc = readIntSysfs("/sys/class/qcom-battery/pen_soc", -1);
    int txSs = readIntSysfs("/sys/class/qcom-battery/pen_tx_ss", 0);
    int txVout = readIntSysfs("/sys/class/qcom-battery/tx_vout", 0);
    int placeErr = readIntSysfs("/sys/class/qcom-battery/pen_place_err", 0);
    std::string mac = readFileTrim("/sys/class/qcom-battery/pen_mac");

    std::string uev = readFileTrim("/sys/devices/platform/soc/soc:qcom,pmic_glink/soc:qcom,pmic_glink:qcom,battery_charger/uevent");
    int chgState = 0;
    size_t p = uev.find("POWER_SUPPLY_REVERSE_PEN_CHG_STATE=");
    if (p != std::string::npos) chgState = atoi(uev.c_str() + p + 35);
    p = uev.find("POWER_SUPPLY_REVERSE_PEN_SOC=");
    if (p != std::string::npos) {
        int uSoc = atoi(uev.c_str() + p + 29);
        if (uSoc >= 0 && uSoc <= 100) soc = uSoc;
    }

    bool docked = (hall3 == 0 || hall4 == 0);
    bool reversed = (hall3 != 0 && hall4 == 0);
    bool validSoc = (soc >= 0 && soc <= 100);
    bool wirelessFresh = docked && !reversed && txVout > 0 && validSoc;

    if (!validSoc) {
        soc = (cachedSoc >= 0 && cachedSoc <= 100) ? cachedSoc : -1;
    } else if (wirelessFresh) {
        saveLastSoc(soc);
    }

    // Ensure wireless TX is not left stuck off on boot/daemon restart when docked normally
    if (docked && !reversed && txVout == 0) {
        enablePenWirelessTx();
    }

    bool charging = docked && !reversed && (txVout > 0 || (txSs > 0 && chgState == 4)) && (placeErr == 0);
    bool btConn = hasPenInputDevice();
    int64_t tNow = nowMs();

    {
        std::lock_guard<std::mutex> lk(gMutex);
        gState.docked = docked;
        gState.reversed = reversed;
        gState.charging = charging;
        gState.wirelessSocFresh = wirelessFresh;
        if (soc >= 0 && soc <= 100) gState.soc = soc;
        gState.txSs = txSs;
        gState.txVout = txVout;
        gState.chgState = chgState;
        gState.placeErr = placeErr;
        if (docked && !reversed) gState.lastDockNormalMs = tNow;
        if (!mac.empty() && mac != "0") gState.mac = mac;
        gState.btConnected = btConn;
    }
    LOGI("Initial pen state: docked=%d reversed=%d hall3=%d hall4=%d charging=%d soc=%d fresh=%d txVout=%d txSs=%d chgState=%d bt=%d mac=%s",
         docked, reversed, hall3, hall4, charging, soc, wirelessFresh, txVout, txSs, chgState, btConn, mac.c_str());
}

static bool isCameraInForeground() {
    std::string top = runCmdCapture("dumpsys window 2>/dev/null | grep -m1 mCurrentFocus");
    return (top.find("camera") != std::string::npos || top.find("Camera") != std::string::npos
            || top.find("GoogleCamera") != std::string::npos || top.find("Aperture") != std::string::npos);
}

static void launchPartialScreenshot() {
    LOGI("Triggering HyperOS Partial Screenshot overlay");
    mkdir(kConfigDir, 0755);
    std::string cmd = std::string("screencap -p ") + kCapFile
            + " && chmod 644 " + kCapFile
            + " && am start -n com.muyu.focuspen/.PartialScreenshotActivity --es path " + kCapFile
            + " >/dev/null 2>&1";
    runCmdBg(cmd);
}

static void executeButtonAction(const std::string &action) {
    if (action.empty() || action == "none") return;
    LOGI("Executing pen button action: %s", action.c_str());
    if (action == "partial_screenshot") {
        launchPartialScreenshot();
    } else if (action == "screenshot") {
        runCmdBg("input keyevent 120");
    } else if (action == "shutter") {
        runCmdBg("input keyevent 27 || input keyevent 24");
    } else if (action == "shutter_or_pulse") {
        if (isCameraInForeground()) {
            LOGI("Focus Button: Camera foreground -> Remote Shutter!");
            runCmdBg("input keyevent 24");
        } else {
            executeButtonAction("pulse");
        }
    } else if (action == "smart_focus") {
        if (isCameraInForeground()) {
            LOGI("Smart Focus: Camera foreground -> Remote Shutter!");
            runCmdBg("input keyevent 24"); // Volume Up acts as universal Android Camera shutter
        } else {
            executeButtonAction("toggle_mode");
        }
    } else if (action == "clear_or_spotlight") {
        std::string cur;
        {
            std::lock_guard<std::mutex> lk(gMutex);
            cur = gCfg.holdMode;
        }
        if (cur == "highlighter") {
            sendUdpToOsd("C|clear");
        } else {
            std::string nextMode;
            {
                std::lock_guard<std::mutex> lk(gMutex);
                gCfg.holdMode = (gCfg.holdMode == "spotlight") ? "laser" : "spotlight";
                nextMode = gCfg.holdMode;
                saveConfigLocked();
            }
            pushPenOsdEvent("mode", nextMode == "spotlight" ? "Spotlight Mode" : "Laser Pointer");
            writeStateFileAndNotify();
        }
    } else if (action == "clear_ink") {
        sendUdpToOsd("C|clear");
    } else if (action == "page_up") {
        runCmdBg("input keyevent 92");
    } else if (action == "page_down") {
        runCmdBg("input keyevent 93");
    } else if (action == "back") {
        runCmdBg("input keyevent 4");
    } else if (action == "home") {
        runCmdBg("input keyevent 3");
    } else if (action == "quick_note") {
        std::string pkg;
        {
            std::lock_guard<std::mutex> lk(gMutex);
            pkg = gCfg.quickNotePkg;
        }
        if (!pkg.empty()) {
            runCmdBg("monkey -p " + pkg + " -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1");
        } else {
            runCmdBg("am start -a android.intent.action.CREATE_NOTE >/dev/null 2>&1 || "
                     "monkey -p com.google.android.keep -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1 || "
                     "am start -n com.muyu.focuspen/.MainActivity >/dev/null 2>&1");
        }
    } else if (action == "pulse") {
        std::string col;
        {
            std::lock_guard<std::mutex> lk(gMutex);
            col = gCfg.laserColor;
        }
        sendUdpToOsd("P|" + col);
    } else if (action == "toggle_mode") {
        std::string nextMode;
        {
            std::lock_guard<std::mutex> lk(gMutex);
            if (gCfg.holdMode == "laser") gCfg.holdMode = "spotlight";
            else if (gCfg.holdMode == "spotlight") gCfg.holdMode = "highlighter";
            else gCfg.holdMode = "laser";
            nextMode = gCfg.holdMode;
            saveConfigLocked();
        }
        std::string lbl = (nextMode == "spotlight") ? "Spotlight Mode"
                : (nextMode == "highlighter" ? "Highlighter Ink" : "Laser Pointer");
        pushPenOsdEvent("mode", lbl);
        writeStateFileAndNotify();
    } else if (action == "set_highlighter") {
        {
            std::lock_guard<std::mutex> lk(gMutex);
            gCfg.holdMode = "highlighter";
            saveConfigLocked();
        }
        pushPenOsdEvent("mode", "Highlighter Ink");
        writeStateFileAndNotify();
    }
}

// =========================================================================
// THREAD 1: NETLINK UEVENT WATCHER (ATTACH / DETACH / CHARGING / SMART CHG)
// =========================================================================

static void *ueventThread(void *) {
    int sock = socket(PF_NETLINK, SOCK_DGRAM | SOCK_CLOEXEC, NETLINK_KOBJECT_UEVENT);
    if (sock < 0) {
        LOGE("netlink uevent socket failed: %s", strerror(errno));
        return nullptr;
    }
    struct sockaddr_nl nls {};
    nls.nl_family = AF_NETLINK;
    nls.nl_pid = getpid();
    nls.nl_groups = 1;
    if (bind(sock, (struct sockaddr *)&nls, sizeof(nls)) < 0) {
        LOGE("netlink bind failed: %s", strerror(errno));
        close(sock);
        return nullptr;
    }

    char buf[4096];
    while (gRunning.load()) {
        struct pollfd pfd { sock, POLLIN, 0 };
        int rc = poll(&pfd, 1, 5000);
        if (rc < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (rc == 0) {
            bool prevDocked = false, prevReversed = false, prevBt = false, prevCharging = false, prevPaused = false;
            int prevSoc = -1;
            {
                std::lock_guard<std::mutex> lk(gMutex);
                prevDocked   = gState.docked;
                prevReversed = gState.reversed;
                prevBt       = gState.btConnected;
                prevCharging = gState.charging;
                prevPaused   = gState.smartChargePaused;
                prevSoc      = gState.soc;
            }
            int hall3Now = readIntSysfs("/sys/class/qcom-battery/pen_hall3", (prevDocked && !prevReversed) ? 0 : 1);
            int hall4Now = readIntSysfs("/sys/class/qcom-battery/pen_hall4", (prevDocked && prevReversed) ? 0 : 1);
            bool dockedNow   = (hall3Now == 0 || hall4Now == 0);
            bool reversedNow = (hall3Now != 0 && hall4Now == 0);
            bool btNow       = hasPenInputDevice();
            int txVoutNow    = (dockedNow && !reversedNow) ? readIntSysfs("/sys/class/qcom-battery/tx_vout", 0) : 0;
            int txSsNow      = (dockedNow && !reversedNow) ? readIntSysfs("/sys/class/qcom-battery/pen_tx_ss", 0) : 0;
            int placeErrNow  = dockedNow ? readIntSysfs("/sys/class/qcom-battery/pen_place_err", 0) : 0;
            int socNow       = (dockedNow && !reversedNow && txVoutNow > 0) ? readIntSysfs("/sys/class/qcom-battery/pen_soc", -1) : -1;
            bool validSoc    = (socNow >= 0 && socNow <= 100);
            if (validSoc) saveLastSoc(socNow);

            bool dockChanged = (dockedNow != prevDocked);
            bool revChanged  = (reversedNow != prevReversed);
            if (dockedNow && !reversedNow && (dockChanged || revChanged)) {
                enablePenWirelessTx();
            }

            {
                std::lock_guard<std::mutex> lk(gMutex);
                gState.docked      = dockedNow;
                gState.reversed    = reversedNow;
                gState.btConnected = btNow;
                gState.txVout      = txVoutNow;
                gState.txSs        = txSsNow;
                gState.placeErr    = placeErrNow;
                if (dockedNow && !reversedNow && (dockChanged || revChanged)) {
                    gState.lastDockNormalMs  = nowMs();
                    gState.wirelessSocFresh  = false;
                    gState.smartChargePaused = false;
                    gState.smartProbeActive  = false;
                } else if (!dockedNow || reversedNow) {
                    gState.wirelessSocFresh  = false;
                    gState.smartChargePaused = false;
                    gState.smartProbeActive  = false;
                }
                if (validSoc) {
                    gState.soc = socNow;
                    gState.wirelessSocFresh = true;
                }
                gState.charging = dockedNow && !reversedNow && !gState.smartChargePaused && (txVoutNow > 0) && (placeErrNow == 0);
            }

            applySmartChargingPolicy(!dockChanged);

            bool curCharging = false, curPaused = false;
            {
                std::lock_guard<std::mutex> lk(gMutex);
                curCharging = gState.charging;
                curPaused   = gState.smartChargePaused;
            }
            if (dockChanged || (dockedNow && revChanged)) {
                if (dockedNow) {
                    sendUdpToOsd("R|144");
                    std::string sub = reversedNow ? "Attached • Reversed"
                            : (curCharging ? "Charging" : "Attached");
                    pushPenOsdEvent("attach", sub);
                } else {
                    sendUdpToOsd("R|120");
                    pushPenOsdEvent("detach", "Ready • 144 Hz Adaptive");
                }
                writeStateFileAndNotify();
            } else if (btNow != prevBt || (validSoc && socNow != prevSoc) || curCharging != prevCharging || curPaused != prevPaused) {
                writeStateFileAndNotify();
            }
            continue;
        }

        ssize_t len = recv(sock, buf, sizeof(buf) - 1, 0);
        if (len <= 0) continue;
        buf[len] = '\0';

        bool isBatteryUevent = false;
        int hall3 = -1;
        int hall4 = -1;
        int penSoc = -1;
        int chgState = -1;
        int placeErr = -1;
        std::string mac;

        size_t i = 0;
        while (i < (size_t)len) {
            const char *line = buf + i;
            size_t slen = strlen(line);
            if (strstr(line, "battery_charger") != nullptr || strncmp(line, "POWER_SUPPLY_PEN_", 17) == 0
                || strncmp(line, "POWER_SUPPLY_REVERSE_PEN_", 25) == 0) {
                isBatteryUevent = true;
            }
            if (strncmp(line, "POWER_SUPPLY_PEN_HALL3=", 23) == 0) hall3 = atoi(line + 23);
            else if (strncmp(line, "POWER_SUPPLY_PEN_HALL4=", 23) == 0) hall4 = atoi(line + 23);
            else if (strncmp(line, "POWER_SUPPLY_REVERSE_PEN_SOC=", 29) == 0) penSoc = atoi(line + 29);
            else if (strncmp(line, "POWER_SUPPLY_REVERSE_PEN_CHG_STATE=", 35) == 0) chgState = atoi(line + 35);
            else if (strncmp(line, "POWER_SUPPLY_PEN_PLACE_ERR=", 27) == 0) placeErr = atoi(line + 27);
            else if (strncmp(line, "POWER_SUPPLY_PEN_MAC=", 21) == 0) mac = std::string(line + 21);
            i += slen + 1;
        }

        if (!isBatteryUevent) continue;

        bool prevDocked, prevReversed, prevCharging, prevPaused;
        int prevPlaceErr, prevSoc;
        {
            std::lock_guard<std::mutex> lk(gMutex);
            prevDocked   = gState.docked;
            prevReversed = gState.reversed;
            prevCharging = gState.charging;
            prevPaused   = gState.smartChargePaused;
            prevPlaceErr = gState.placeErr;
            prevSoc      = gState.soc;
        }

        if (hall3 < 0) hall3 = readIntSysfs("/sys/class/qcom-battery/pen_hall3", (prevDocked && !prevReversed) ? 0 : 1);
        if (hall4 < 0) hall4 = readIntSysfs("/sys/class/qcom-battery/pen_hall4", (prevDocked && prevReversed) ? 0 : 1);
        int txVout = readIntSysfs("/sys/class/qcom-battery/tx_vout", 0);
        int txSs   = readIntSysfs("/sys/class/qcom-battery/pen_tx_ss", 0);
        if (penSoc < 0 || penSoc > 100) penSoc = readIntSysfs("/sys/class/qcom-battery/pen_soc", -1);
        if (placeErr < 0) placeErr = readIntSysfs("/sys/class/qcom-battery/pen_place_err", 0);

        bool nowDocked   = (hall3 == 0 || hall4 == 0);
        bool nowReversed = (hall3 != 0 && hall4 == 0);
        bool btNow       = hasPenInputDevice();
        bool validSoc    = (nowDocked && !nowReversed && txVout > 0 && penSoc >= 0 && penSoc <= 100);
        if (validSoc) saveLastSoc(penSoc);

        bool dockChanged     = (nowDocked != prevDocked);
        bool revChanged      = (nowReversed != prevReversed);
        bool placeErrChanged = (placeErr != prevPlaceErr && placeErr == 1);
        bool socChanged      = (validSoc && penSoc != prevSoc);

        if (nowDocked && !nowReversed && (dockChanged || revChanged)) {
            enablePenWirelessTx();
        }

        {
            std::lock_guard<std::mutex> lk(gMutex);
            gState.docked   = nowDocked;
            gState.reversed = nowReversed;
            gState.txVout   = txVout;
            gState.txSs     = txSs;
            if (chgState >= 0) gState.chgState = chgState;
            gState.placeErr = placeErr;
            if (!mac.empty() && mac != "0") gState.mac = mac;
            gState.btConnected = btNow;
            if (nowDocked && !nowReversed && (dockChanged || revChanged)) {
                gState.lastDockNormalMs  = nowMs();
                gState.wirelessSocFresh  = false;
                gState.smartChargePaused = false;
                gState.smartProbeActive  = false;
            } else if (!nowDocked || nowReversed) {
                gState.wirelessSocFresh  = false;
                gState.smartChargePaused = false;
                gState.smartProbeActive  = false;
            }
            if (validSoc) {
                gState.soc = penSoc;
                gState.wirelessSocFresh = true;
            }
            gState.charging = nowDocked && !nowReversed && !gState.smartChargePaused
                    && (txVout > 0 || (txSs > 0 && gState.chgState == 4)) && (placeErr == 0);
        }

        applySmartChargingPolicy(!dockChanged);

        bool nowCharging = false, nowPaused = false;
        int effSoc = -1;
        {
            std::lock_guard<std::mutex> lk(gMutex);
            nowCharging = gState.charging;
            nowPaused   = gState.smartChargePaused;
            effSoc      = effectiveSocLocked();
        }
        bool chgChanged = (nowCharging != prevCharging || nowPaused != prevPaused);

        if (dockChanged || (nowDocked && revChanged)) {
            if (nowDocked) {
                sendUdpToOsd("R|144");
                std::string sub = nowReversed
                        ? "Attached • Reversed"
                        : (nowPaused
                           ? ("Smart Charge • Paused " + (effSoc >= 0 ? std::to_string(effSoc) + "%" : ""))
                           : (nowCharging ? "Charging" : "Attached"));
                pushPenOsdEvent("attach", sub);
            } else {
                sendUdpToOsd("R|120");
                pushPenOsdEvent("detach", "Ready • 144 Hz Adaptive");
            }
            writeStateFileAndNotify();
        } else if (placeErrChanged) {
            pushPenOsdEvent("place_err", "Adjust Pen Position");
            writeStateFileAndNotify();
        } else if (socChanged || chgChanged) {
            writeStateFileAndNotify();
        }
    }
    close(sock);
    return nullptr;
}

// =========================================================================
// THREAD 2: ZERO-DROP ADAPTIVE 144Hz VRR ENGINE (PEN READY + FINGER 144Hz)
// =========================================================================
// Watches /dev/hidraw* (BLE tip pressure), NVTCapacitivePenM80p-merged (hover/touch),
// and NVTCapacitiveTouchScreen (finger touch) in a single 0%-idle-CPU poll() loop:
//   - Pen Docked              -> 144 Hz (full native refresh rate)
//   - Pen Detached & Ready    -> 120 Hz armed (NT36532 stylus beacon warm -> 0% 2-tap drops!)
//   - Finger Touching Screen  -> 144 Hz immediately (buttery 144 Hz finger scrolling!)
//   - 420ms after Finger Lift -> smoothly re-arms 120 Hz BEFORE pen reaches glass!
//   - Pen Tip Contact / Hover -> immediately cancels finger 144 Hz and locks 120 Hz!

static int openInputByName(const char *exactName);

static int openFocusPenHidraw() {
    for (int i = 0; i < 16; ++i) {
        char uevPath[128];
        snprintf(uevPath, sizeof(uevPath), "/sys/class/hidraw/hidraw%d/device/uevent", i);
        std::string uev = readFileTrim(uevPath);
        if (uev.find("Xiaomi Focus Pen") != std::string::npos || uev.find("00004D80") != std::string::npos) {
            char devPath[64];
            snprintf(devPath, sizeof(devPath), "/dev/hidraw%d", i);
            int fd = open(devPath, O_RDONLY | O_NONBLOCK | O_CLOEXEC);
            if (fd >= 0) {
                LOGI("Opened %s for Zero-Drop Adaptive 144Hz VRR handoff", devPath);
                return fd;
            }
        }
    }
    return -1;
}

static void *hidrawVrrThread(void *) {
    int hfd = -1;
    int touchFd = -1;
    int penDigFd = -1;
    bool fingerDown = false;
    bool penHoverOrDown = false;
    bool in144Boost = false;
    int64_t fingerLiftTs = 0;
    int64_t lastScanTs = 0;
    bool lastKnownDocked = true;
    uint8_t hbuf[64];

    while (gRunning.load()) {
        int64_t tNow = nowMs();
        if (tNow - lastScanTs >= 1500) {
            lastScanTs = tNow;
            if (hfd < 0)      hfd      = openFocusPenHidraw();
            if (touchFd < 0)  touchFd  = openInputByName("NVTCapacitiveTouchScreen");
            if (penDigFd < 0) penDigFd = openInputByName("NVTCapacitivePenM80p-merged");
            if (penDigFd < 0) penDigFd = openInputByName("NVTCapacitivePenM80p");
        }

        bool docked = true;
        {
            std::lock_guard<std::mutex> lk(gMutex);
            docked = gState.docked;
        }
        if (docked != lastKnownDocked) {
            lastKnownDocked = docked;
            if (docked) {
                in144Boost = false;
                fingerLiftTs = 0;
                sendUdpToOsd("R|144");
            } else {
                in144Boost = false;
                fingerLiftTs = 0;
                sendUdpToOsd("R|120");
            }
        }

        // If finger lifted while pen is detached, re-arm 120Hz after 420ms so 1st pen tap NEVER misses!
        if (!docked && in144Boost && !fingerDown && fingerLiftTs > 0 && (tNow - fingerLiftTs) >= 420) {
            in144Boost = false;
            fingerLiftTs = 0;
            sendUdpToOsd("R|120");
        }

        struct pollfd pfds[3];
        int nfds = 0;
        int idxH = -1, idxT = -1, idxP = -1;
        if (hfd >= 0)      { idxH = nfds; pfds[nfds++] = { hfd,      POLLIN, 0 }; }
        if (touchFd >= 0)  { idxT = nfds; pfds[nfds++] = { touchFd,  POLLIN, 0 }; }
        if (penDigFd >= 0) { idxP = nfds; pfds[nfds++] = { penDigFd, POLLIN, 0 }; }

        if (nfds == 0) {
            usleep(400 * 1000);
            continue;
        }

        int timeoutMs = (!docked && in144Boost && !fingerDown && fingerLiftTs > 0) ? 60 : 800;
        int rc = poll(pfds, nfds, timeoutMs);
        if (rc <= 0) continue;
        tNow = nowMs();

        // 1. HIDRAW BLE tip-pressure / contact report (instant <1ms wake)
        if (idxH >= 0) {
            if (pfds[idxH].revents & (POLLERR | POLLHUP | POLLNVAL)) {
                close(hfd); hfd = -1;
            } else if (pfds[idxH].revents & POLLIN) {
                ssize_t n = read(hfd, hbuf, sizeof(hbuf));
                if (n >= 3 && hbuf[0] == 0x05) {
                    int16_t pressure = (int16_t)((uint16_t)hbuf[1] | ((uint16_t)hbuf[2] << 8));
                    if (pressure > 0) {
                        in144Boost = false;
                        fingerLiftTs = 0;
                        sendUdpToOsd("R|120");
                    }
                }
            }
        }

        // 2. Stylus digitizer hover / touch (keeps 120Hz solid while pen is active)
        if (idxP >= 0) {
            if (pfds[idxP].revents & (POLLERR | POLLHUP | POLLNVAL)) {
                close(penDigFd); penDigFd = -1;
                penHoverOrDown = false;
            } else if (pfds[idxP].revents & POLLIN) {
                struct input_event evs[32];
                ssize_t n = read(penDigFd, evs, sizeof(evs));
                if (n > 0) {
                    int cnt = (int)(n / sizeof(struct input_event));
                    for (int k = 0; k < cnt; ++k) {
                        const auto &e = evs[k];
                        if (e.type == EV_KEY && (e.code == BTN_TOOL_PEN || e.code == BTN_TOUCH)) {
                            if (e.value == 1) {
                                penHoverOrDown = true;
                                if (in144Boost) {
                                    in144Boost = false;
                                    fingerLiftTs = 0;
                                    sendUdpToOsd("R|120");
                                }
                            } else if (e.code == BTN_TOOL_PEN && e.value == 0) {
                                penHoverOrDown = false;
                            }
                        }
                    }
                }
            }
        }

        // 3. Finger touchscreen (boosts to 144Hz while finger scrolls, re-arms 120Hz 420ms after lift)
        if (idxT >= 0) {
            if (pfds[idxT].revents & (POLLERR | POLLHUP | POLLNVAL)) {
                close(touchFd); touchFd = -1;
                fingerDown = false;
            } else if (pfds[idxT].revents & POLLIN) {
                struct input_event evs[64];
                ssize_t n = read(touchFd, evs, sizeof(evs));
                if (n > 0) {
                    int cnt = (int)(n / sizeof(struct input_event));
                    for (int k = 0; k < cnt; ++k) {
                        const auto &e = evs[k];
                        if (e.type == EV_KEY && e.code == BTN_TOUCH) {
                            if (e.value == 1) {
                                fingerDown = true;
                                fingerLiftTs = 0;
                                if (!docked && !penHoverOrDown && !in144Boost) {
                                    in144Boost = true;
                                    sendUdpToOsd("R|144");
                                }
                            } else if (e.value == 0) {
                                fingerDown = false;
                                if (!docked && in144Boost) {
                                    fingerLiftTs = tNow;
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (hfd >= 0) close(hfd);
    if (touchFd >= 0) close(touchFd);
    if (penDigFd >= 0) close(penDigFd);
    return nullptr;
}

// =========================================================================
// THREAD 3: EVDEV INTERCEPTOR (LASER / SPOTLIGHT / HIGHLIGHTER / BUTTONS)
// =========================================================================

static int openInputByName(const char *exactName) {
    DIR *dir = opendir("/dev/input");
    if (!dir) return -1;
    struct dirent *ent;
    int foundFd = -1;
    while ((ent = readdir(dir)) != nullptr) {
        if (strncmp(ent->d_name, "event", 5) != 0) continue;
        char path[128];
        snprintf(path, sizeof(path), "/dev/input/%s", ent->d_name);
        int fd = open(path, O_RDONLY | O_NONBLOCK | O_CLOEXEC);
        if (fd < 0) continue;
        char name[256] = {0};
        if (ioctl(fd, EVIOCGNAME(sizeof(name) - 1), name) >= 0 && strcmp(name, exactName) == 0) {
            foundFd = fd;
            break;
        }
        close(fd);
    }
    closedir(dir);
    return foundFd;
}

static int createVirtualMouseUinput() {
    int fd = open("/dev/uinput", O_WRONLY | O_NONBLOCK | O_CLOEXEC);
    if (fd < 0) return -1;
    ioctl(fd, UI_SET_EVBIT, EV_KEY);
    ioctl(fd, UI_SET_EVBIT, EV_REL);
    ioctl(fd, UI_SET_RELBIT, REL_X);
    ioctl(fd, UI_SET_RELBIT, REL_Y);
    ioctl(fd, UI_SET_RELBIT, REL_WHEEL);
    for (int b = BTN_LEFT; b <= BTN_TASK; ++b) ioctl(fd, UI_SET_KEYBIT, b);

    struct uinput_setup usetup {};
    usetup.id.bustype = BUS_VIRTUAL;
    usetup.id.vendor  = 0x0022;
    usetup.id.product = 0x4d80;
    strncpy(usetup.name, "Xiaomi Focus Pen Pointer", UINPUT_MAX_NAME_SIZE - 1);
    if (ioctl(fd, UI_DEV_SETUP, &usetup) < 0 || ioctl(fd, UI_DEV_CREATE) < 0) {
        close(fd);
        return -1;
    }
    return fd;
}

static void emitUinput(int ufd, uint16_t type, uint16_t code, int32_t value) {
    if (ufd < 0) return;
    struct input_event ev {};
    ev.type = type;
    ev.code = code;
    ev.value = value;
    write(ufd, &ev, sizeof(ev));
}

struct ButtonTracker {
    bool down = false;
    bool longFired = false;
    int64_t downTs = 0;
    int64_t lastShortUpTs = 0;
    bool pendingSingle = false;
};

static bool isFocusClickKey(uint16_t code) {
    // Real Focus button click keycodes on "Xiaomi Focus Pen Keyboard" (Report ID 0x02).
    // NEVER include KEY_KPPLUS (0x4e/78) — Linux HID maps Report ID 0x05 tip pressure telemetry to KEY_KPPLUS!
    return (code >= KEY_F13 && code <= KEY_F19)
            || code == KEY_COMPOSE
            || code == KEY_END
            || code == KEY_DELETE
            || code == KEY_KPENTER;
}

static void *inputThread(void *) {
    int mouseFd = -1, kbdFd = -1;
    int uinputFd = -1;
    int64_t lastImuMoveTs = 0;
    ButtonTracker upperBtn, lowerBtn, focusBtn;

    while (gRunning.load()) {
        if (mouseFd < 0 && kbdFd < 0) {
            mouseFd = openInputByName("Xiaomi Focus Pen Mouse");
            kbdFd   = openInputByName("Xiaomi Focus Pen Keyboard");
            // IMPORTANT: Do NOT open/grab "Xiaomi Focus Pen" (event20) — it is Report ID 0x05
            // tip-pressure/tilt telemetry stream mis-mapped to KEY_KPPLUS by generic Linux HID!
            if (mouseFd >= 0) ioctl(mouseFd, EVIOCGRAB, 1);
            if (kbdFd >= 0)   ioctl(kbdFd, EVIOCGRAB, 1);
            if (mouseFd >= 0 || kbdFd >= 0) {
                LOGI("Grabbed Focus Pen input nodes: mouse=%d kbd=%d (ignoring event20 telemetry)", mouseFd, kbdFd);
                {
                    std::lock_guard<std::mutex> lk(gMutex);
                    gState.btConnected = true;
                }
                writeStateFileAndNotify();
            } else {
                usleep(600 * 1000);
                continue;
            }
        }

        std::string curMode, curColor, fShort, fDouble, upShort, upLong, loShort, loLong;
        float speed = 1.35f, size = 1.0f;
        int spotR = 135;
        {
            std::lock_guard<std::mutex> lk(gMutex);
            curMode  = gCfg.holdMode;
            curColor = gCfg.laserColor;
            speed    = gCfg.pointerSpeed;
            size     = gCfg.pointerSize;
            spotR    = gCfg.spotlightRadius;
            fShort   = gCfg.focusShort;
            fDouble  = gCfg.focusDouble;
            upShort  = gCfg.upperShort;
            upLong   = gCfg.upperLong;
            loShort  = gCfg.lowerShort;
            loLong   = gCfg.lowerLong;
        }
        if (curMode == "mouse" && uinputFd < 0) {
            uinputFd = createVirtualMouseUinput();
        } else if (curMode != "mouse" && uinputFd >= 0) {
            ioctl(uinputFd, UI_DEV_DESTROY);
            close(uinputFd);
            uinputFd = -1;
        }

        struct pollfd pfds[2];
        int nfds = 0;
        int idxMouse = -1, idxKbd = -1;
        if (mouseFd >= 0) { idxMouse = nfds; pfds[nfds++] = { mouseFd, POLLIN, 0 }; }
        if (kbdFd >= 0)   { idxKbd   = nfds; pfds[nfds++] = { kbdFd,   POLLIN, 0 }; }

        int pollTimeout = (upperBtn.down || lowerBtn.down || focusBtn.down || focusBtn.pendingSingle) ? 40 : 500;
        int rc = poll(pfds, nfds, pollTimeout);
        int64_t tNow = nowMs();

        // Check long-press timers (>= 380ms)
        if (upperBtn.down && !upperBtn.longFired && (tNow - upperBtn.downTs) >= 380) {
            upperBtn.longFired = true;
            if (curMode != "mouse") executeButtonAction(upLong);
        }
        if (lowerBtn.down && !lowerBtn.longFired && (tNow - lowerBtn.downTs) >= 380) {
            lowerBtn.longFired = true;
            if (curMode != "mouse") executeButtonAction(loLong);
        }
        if (focusBtn.down && !focusBtn.longFired && (tNow - focusBtn.downTs) >= 400) {
            focusBtn.longFired = true;
            if (curMode != "mouse" && (tNow - lastImuMoveTs) > 400) executeButtonAction("pulse");
        }
        if (focusBtn.pendingSingle && (tNow - focusBtn.lastShortUpTs) >= 280) {
            focusBtn.pendingSingle = false;
            if (curMode != "mouse" && (tNow - lastImuMoveTs) > 400) executeButtonAction(fShort);
        }

        if (rc <= 0) continue;

        bool disconnected = false;
        for (int i = 0; i < nfds; ++i) {
            if (pfds[i].revents & (POLLERR | POLLHUP | POLLNVAL)) {
                disconnected = true;
                break;
            }
        }
        if (disconnected) {
            LOGI("Focus Pen input nodes disconnected, waiting for reconnect...");
            if (mouseFd >= 0) { ioctl(mouseFd, EVIOCGRAB, 0); close(mouseFd); mouseFd = -1; }
            if (kbdFd >= 0)   { ioctl(kbdFd, EVIOCGRAB, 0); close(kbdFd); kbdFd = -1; }
            upperBtn = {}; lowerBtn = {}; focusBtn = {};
            {
                std::lock_guard<std::mutex> lk(gMutex);
                gState.btConnected = false;
            }
            writeStateFileAndNotify();
            continue;
        }

        // 1. IMU Relative Motion (Xiaomi Focus Pen Mouse -> Laser / Spotlight / Highlighter / Air Mouse)
        if (idxMouse >= 0 && (pfds[idxMouse].revents & POLLIN)) {
            struct input_event evs[64];
            ssize_t n = read(mouseFd, evs, sizeof(evs));
            if (n > 0) {
                int cnt = (int)(n / sizeof(struct input_event));
                int accDx = 0, accDy = 0;
                for (int k = 0; k < cnt; ++k) {
                    const auto &e = evs[k];
                    if (curMode == "mouse") {
                        if (e.type == EV_REL || e.type == EV_KEY || e.type == EV_SYN) {
                            emitUinput(uinputFd, e.type, e.code, e.value);
                        }
                    } else {
                        if (e.type == EV_REL) {
                            if (e.code == REL_X) accDx += e.value;
                            else if (e.code == REL_Y) accDy += e.value;
                        } else if (e.type == EV_KEY && e.value == 1 && (e.code == BTN_LEFT || e.code == BTN_RIGHT)) {
                            sendUdpToOsd("P|" + curColor);
                        }
                    }
                }
                if (curMode != "mouse" && (accDx != 0 || accDy != 0)) {
                    lastImuMoveTs = tNow;
                    focusBtn.pendingSingle = false; // Never fire a short-click after IMU motion
                    float sdx = accDx * speed;
                    float sdy = accDy * speed;
                    char pkt[160];
                    snprintf(pkt, sizeof(pkt), "M|%s|%.2f|%.2f|%s|%.2f|%d",
                             curMode.c_str(), sdx, sdy, curColor.c_str(), size, spotR);
                    sendUdpToOsd(pkt);
                }
            }
        }

        // 2. Side & Focus Buttons (Xiaomi Focus Pen Keyboard: KEY_PAGEUP=Secondary/Upper, KEY_PAGEDOWN=Primary/Lower)
        if (idxKbd >= 0 && (pfds[idxKbd].revents & POLLIN)) {
            struct input_event evs[32];
            ssize_t n = read(kbdFd, evs, sizeof(evs));
            if (n > 0) {
                int cnt = (int)(n / sizeof(struct input_event));
                for (int k = 0; k < cnt; ++k) {
                    const auto &e = evs[k];
                    if (e.type != EV_KEY || e.value == 2) continue;
                    if (curMode == "mouse") {
                        if (e.code == KEY_PAGEDOWN) {
                            emitUinput(uinputFd, EV_KEY, BTN_LEFT, e.value);
                            emitUinput(uinputFd, EV_SYN, SYN_REPORT, 0);
                        } else if (e.code == KEY_PAGEUP) {
                            emitUinput(uinputFd, EV_KEY, BTN_RIGHT, e.value);
                            emitUinput(uinputFd, EV_SYN, SYN_REPORT, 0);
                        }
                        continue;
                    }
                    if (e.code == KEY_PAGEUP) {
                        if (e.value == 1) {
                            upperBtn.down = true;
                            upperBtn.longFired = false;
                            upperBtn.downTs = tNow;
                        } else if (e.value == 0 && upperBtn.down) {
                            bool wasLong = upperBtn.longFired;
                            upperBtn.down = false;
                            if (!wasLong) executeButtonAction(upShort);
                        }
                    } else if (e.code == KEY_PAGEDOWN) {
                        if (e.value == 1) {
                            lowerBtn.down = true;
                            lowerBtn.longFired = false;
                            lowerBtn.downTs = tNow;
                        } else if (e.value == 0 && lowerBtn.down) {
                            bool wasLong = lowerBtn.longFired;
                            lowerBtn.down = false;
                            if (!wasLong) executeButtonAction(loShort);
                        }
                    } else if (isFocusClickKey(e.code)) {
                        if (e.value == 1) {
                            focusBtn.down = true;
                            focusBtn.longFired = false;
                            focusBtn.downTs = tNow;
                        } else if (e.value == 0 && focusBtn.down) {
                            bool wasLong = focusBtn.longFired;
                            focusBtn.down = false;
                            if (!wasLong && (tNow - lastImuMoveTs) > 400) {
                                if (focusBtn.pendingSingle && (tNow - focusBtn.lastShortUpTs) < 280) {
                                    focusBtn.pendingSingle = false;
                                    executeButtonAction(fDouble);
                                } else {
                                    focusBtn.pendingSingle = true;
                                    focusBtn.lastShortUpTs = tNow;
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (mouseFd >= 0) close(mouseFd);
    if (kbdFd >= 0) close(kbdFd);
    if (uinputFd >= 0) { ioctl(uinputFd, UI_DEV_DESTROY); close(uinputFd); }
    return nullptr;
}

// =========================================================================
// THREAD 4: LOCALHOST HTTP API SERVER (127.0.0.1:47624)
// =========================================================================

static void handleHttpClient(int cfd) {
    char reqBuf[4096] = {0};
    struct timeval tv { 2, 0 };
    setsockopt(cfd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    ssize_t n = recv(cfd, reqBuf, sizeof(reqBuf) - 1, 0);
    if (n <= 0) { close(cfd); return; }

    std::string req(reqBuf, (size_t)n);
    std::string method, path, body;
    size_t sp1 = req.find(' ');
    size_t sp2 = (sp1 != std::string::npos) ? req.find(' ', sp1 + 1) : std::string::npos;
    if (sp1 != std::string::npos && sp2 != std::string::npos) {
        method = req.substr(0, sp1);
        path = req.substr(sp1 + 1, sp2 - sp1 - 1);
    }
    size_t hdrEnd = req.find("\r\n\r\n");
    if (hdrEnd != std::string::npos) body = req.substr(hdrEnd + 4);

    std::string respJson = "{\"ok\":false,\"error\":\"unknown\"}";

    if (path == "/cap.png") {
        FILE *f = fopen(kCapFile, "rb");
        if (f) {
            fseek(f, 0, SEEK_END);
            long sz = ftell(f);
            fseek(f, 0, SEEK_SET);
            if (sz > 0 && sz < 32 * 1024 * 1024) {
                std::vector<char> img((size_t)sz);
                size_t got = fread(img.data(), 1, (size_t)sz, f);
                fclose(f);
                char hdr[256];
                int hlen = snprintf(hdr, sizeof(hdr),
                                    "HTTP/1.1 200 OK\r\nContent-Type: image/png\r\n"
                                    "Content-Length: %zu\r\nConnection: close\r\n\r\n", got);
                send(cfd, hdr, (size_t)hlen, 0);
                size_t sent = 0;
                while (sent < got) {
                    ssize_t w = send(cfd, img.data() + sent, got - sent, 0);
                    if (w <= 0) break;
                    sent += (size_t)w;
                }
                close(cfd);
                return;
            }
            fclose(f);
        }
        const char *nf = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
        send(cfd, nf, strlen(nf), 0);
        close(cfd);
        return;
    }

    if (path == "/status") {
        int hall3 = readIntSysfs("/sys/class/qcom-battery/pen_hall3", -1);
        int hall4 = readIntSysfs("/sys/class/qcom-battery/pen_hall4", -1);
        int txVout = readIntSysfs("/sys/class/qcom-battery/tx_vout", 0);
        int soc = readIntSysfs("/sys/class/qcom-battery/pen_soc", -1);
        int txSs = readIntSysfs("/sys/class/qcom-battery/pen_tx_ss", 0);
        int placeErr = readIntSysfs("/sys/class/qcom-battery/pen_place_err", 0);
        bool btConn = hasPenInputDevice();
        {
            std::lock_guard<std::mutex> lk(gMutex);
            if (hall3 >= 0 || hall4 >= 0) {
                int h3 = (hall3 >= 0) ? hall3 : ((gState.docked && !gState.reversed) ? 0 : 1);
                int h4 = (hall4 >= 0) ? hall4 : ((gState.docked && gState.reversed) ? 0 : 1);
                gState.docked   = (h3 == 0 || h4 == 0);
                gState.reversed = (h3 != 0 && h4 == 0);
            }
            gState.txVout = txVout;
            gState.txSs = txSs;
            gState.placeErr = placeErr;
            bool freshWireless = gState.docked && !gState.reversed && txVout > 0 && soc >= 0 && soc <= 100;
            if (freshWireless) {
                gState.soc = soc;
                gState.wirelessSocFresh = true;
                saveLastSoc(soc);
            }
            gState.charging = gState.docked && !gState.reversed && !gState.smartChargePaused
                    && (txVout > 0 || (txSs > 0 && gState.chgState == 4)) && (placeErr == 0);
            gState.btConnected = btConn;
            respJson = buildStatusJsonLocked();
        }
    } else if (path == "/config" && method == "POST") {
        {
            std::lock_guard<std::mutex> lk(gMutex);
            gCfg.holdMode           = extractJsonString(body, "holdMode", gCfg.holdMode);
            gCfg.focusShort         = extractJsonString(body, "focusShort", gCfg.focusShort);
            gCfg.focusDouble        = extractJsonString(body, "focusDouble", gCfg.focusDouble);
            gCfg.upperShort         = extractJsonString(body, "upperShort", gCfg.upperShort);
            gCfg.upperLong          = extractJsonString(body, "upperLong", gCfg.upperLong);
            gCfg.lowerShort         = extractJsonString(body, "lowerShort", gCfg.lowerShort);
            gCfg.lowerLong          = extractJsonString(body, "lowerLong", gCfg.lowerLong);
            gCfg.quickNotePkg       = extractJsonString(body, "quickNotePkg", gCfg.quickNotePkg);
            gCfg.laserColor         = extractJsonString(body, "laserColor", gCfg.laserColor);
            gCfg.pointerSpeed       = std::max(0.4f, std::min(3.0f, extractJsonFloat(body, "pointerSpeed", gCfg.pointerSpeed)));
            gCfg.pointerSize        = std::max(0.5f, std::min(2.0f, extractJsonFloat(body, "pointerSize", gCfg.pointerSize)));
            gCfg.spotlightRadius    = std::max(70, std::min(240, extractJsonInt(body, "spotlightRadius", gCfg.spotlightRadius)));
            gCfg.smartCharging      = extractJsonBool(body, "smartCharging", gCfg.smartCharging);
            gCfg.chargeStopPct      = extractJsonInt(body, "chargeStopPct", gCfg.chargeStopPct);
            gCfg.chargeStartPct     = extractJsonInt(body, "chargeStartPct", gCfg.chargeStartPct);
            gCfg.showPenOsd         = extractJsonBool(body, "showPenOsd", gCfg.showPenOsd);
            gCfg.hideStatusBarNotif = extractJsonBool(body, "hideStatusBarNotif", gCfg.hideStatusBarNotif);
            clampSmartChargeThresholdsLocked();
            saveConfigLocked();
        }
        applySmartChargingPolicy(false);
        applyStatusBarNotifPolicy();
        {
            std::lock_guard<std::mutex> lk(gMutex);
            respJson = buildStatusJsonLocked();
        }
        writeStateFileAndNotify();
    } else if (path == "/reset_defaults" && method == "POST") {
        {
            std::lock_guard<std::mutex> lk(gMutex);
            gCfg = PenConfig{};
            saveConfigLocked();
        }
        applySmartChargingPolicy(false);
        applyStatusBarNotifPolicy();
        {
            std::lock_guard<std::mutex> lk(gMutex);
            respJson = buildStatusJsonLocked();
        }
        writeStateFileAndNotify();
    } else if (path == "/ble_info" && method == "POST") {
        int bSoc = extractJsonInt(body, "bleSoc", -1);
        std::string fw = extractJsonString(body, "fwVersion", "");
        std::string hw = extractJsonString(body, "hwVersion", "");
        std::string mfg = extractJsonString(body, "manufacturer", "");
        bool dfu = extractJsonBool(body, "dfuMode", false);
        if (bSoc >= 0 && bSoc <= 100) saveLastSoc(bSoc);
        {
            std::lock_guard<std::mutex> lk(gMutex);
            if (bSoc >= 0 && bSoc <= 100) {
                gState.bleSoc = bSoc;
                if (!gState.wirelessSocFresh) gState.soc = bSoc;
            }
            if (!fw.empty()) gState.fwVersion = fw;
            if (!hw.empty()) gState.hwVersion = hw;
            if (!mfg.empty()) gState.manufacturer = mfg;
            gState.dfuMode = dfu;
        }
        applySmartChargingPolicy(false);
        {
            std::lock_guard<std::mutex> lk(gMutex);
            respJson = buildStatusJsonLocked();
        }
        writeStateFileAndNotify();
    } else if (path == "/dfu_power" && method == "POST") {
        bool en = extractJsonBool(body, "enable", false);
        {
            std::lock_guard<std::mutex> lk(gMutex);
            gState.dfuPowerBoost = en;
        }
        applySmartChargingPolicy(false);
        {
            std::lock_guard<std::mutex> lk(gMutex);
            respJson = buildStatusJsonLocked();
        }
    } else if (path == "/cycle_mode" && method == "POST") {
        std::string nextMode;
        {
            std::lock_guard<std::mutex> lk(gMutex);
            if (gCfg.holdMode == "laser") gCfg.holdMode = "spotlight";
            else if (gCfg.holdMode == "spotlight") gCfg.holdMode = "highlighter";
            else if (gCfg.holdMode == "highlighter") gCfg.holdMode = "mouse";
            else gCfg.holdMode = "laser";
            nextMode = gCfg.holdMode;
            saveConfigLocked();
            respJson = buildStatusJsonLocked();
        }
        std::string label = (nextMode == "laser") ? "Laser Pointer"
                : (nextMode == "spotlight" ? "Spotlight Projector"
                   : (nextMode == "highlighter" ? "Highlighter Ink" : "Air Mouse"));
        pushPenOsdEvent("mode", label);
        writeStateFileAndNotify();
    } else if (path == "/partial_screenshot" && method == "POST") {
        launchPartialScreenshot();
        respJson = "{\"ok\":true}";
    } else if (path == "/preview" && method == "POST") {
        std::string kind = extractJsonString(body, "kind", "attach");
        if (kind == "attach") {
            pushPenOsdEvent("preview", "Charging");
        } else if (kind == "detach") {
            pushPenOsdEvent("detach", "Ready • 144 Hz Adaptive");
        } else if (kind == "smart_pause") {
            pushPenOsdEvent("preview", "Smart Charge • Paused 80%");
        } else if (kind == "laser" || kind == "spotlight" || kind == "highlighter") {
            std::string col; float sz; int rad;
            {
                std::lock_guard<std::mutex> lk(gMutex);
                col = gCfg.laserColor; sz = gCfg.pointerSize; rad = gCfg.spotlightRadius;
            }
            for (int i = 0; i < 24; ++i) {
                float dx = cosf(i * 0.35f) * 18.0f;
                float dy = sinf(i * 0.70f) * 12.0f;
                char pkt[160];
                snprintf(pkt, sizeof(pkt), "M|%s|%.2f|%.2f|%s|%.2f|%d",
                         kind.c_str(), dx, dy, col.c_str(), sz, rad);
                sendUdpToOsd(pkt);
                usleep(28 * 1000);
            }
        }
        respJson = "{\"ok\":true}";
    }

    char hdr[256];
    int hlen = snprintf(hdr, sizeof(hdr),
                        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                        "Content-Length: %zu\r\nConnection: close\r\n\r\n",
                        respJson.size());
    send(cfd, hdr, (size_t)hlen, 0);
    send(cfd, respJson.data(), respJson.size(), 0);
    close(cfd);
}

static void runHttpServer() {
    int sfd = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (sfd < 0) {
        LOGE("http socket failed");
        return;
    }
    int yes = 1;
    setsockopt(sfd, SOL_SOCKET, SO_REUSEADDR, &yes, sizeof(yes));
    struct sockaddr_in addr {};
    addr.sin_family = AF_INET;
    addr.sin_port = htons(kHttpPort);
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    if (bind(sfd, (struct sockaddr *)&addr, sizeof(addr)) < 0 || listen(sfd, 8) < 0) {
        LOGE("http bind/listen failed: %s", strerror(errno));
        close(sfd);
        return;
    }
    LOGI("MuyuFocusPen HTTP control server listening on 127.0.0.1:%d", kHttpPort);
    while (gRunning.load()) {
        int cfd = accept(sfd, nullptr, nullptr);
        if (cfd < 0) {
            if (errno == EINTR) continue;
            usleep(50 * 1000);
            continue;
        }
        handleHttpClient(cfd);
    }
    close(sfd);
}

static void onSig(int) {
    gRunning.store(false);
}

static void *delayedBootSyncThread(void *) {
    sleep(4);
    if (!gRunning.load()) return nullptr;
    applyStatusBarNotifPolicy();
    bool dockedNow = true;
    {
        std::lock_guard<std::mutex> lk(gMutex);
        dockedNow = gState.docked;
    }
    sendUdpToOsd(dockedNow ? "R|144" : "R|120");
    runCmdBg("am startservice -n org.lineageos.pen/.PenService --ez refresh_probe false >/dev/null 2>&1");
    sleep(6);
    if (!gRunning.load()) return nullptr;
    applyStatusBarNotifPolicy();
    return nullptr;
}

} // namespace

int main() {
    signal(SIGPIPE, SIG_IGN);
    signal(SIGTERM, onSig);
    signal(SIGINT, onSig);

    LOGI("MuyuFocusPen daemon v1.2.3 starting (144Hz Adaptive VRR + Smart Charging + HyperOS Controls)...");
    loadConfig();
    readInitialSysfsState();
    applySmartChargingPolicy(false);
    applyStatusBarNotifPolicy();
    writeStateFileAndNotify();

    pthread_t tUev, tInp, tHid, tSync;
    pthread_create(&tUev,  nullptr, ueventThread, nullptr);
    pthread_create(&tInp,  nullptr, inputThread, nullptr);
    pthread_create(&tHid,  nullptr, hidrawVrrThread, nullptr);
    pthread_create(&tSync, nullptr, delayedBootSyncThread, nullptr);
    pthread_detach(tSync);

    runHttpServer();

    gRunning.store(false);
    pthread_join(tUev, nullptr);
    pthread_join(tInp, nullptr);
    pthread_join(tHid, nullptr);
    return 0;
}
