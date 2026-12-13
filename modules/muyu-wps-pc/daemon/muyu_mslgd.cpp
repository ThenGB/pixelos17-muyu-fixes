#include <time.h>
#include <android/log.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <grp.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mount.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/system_properties.h>
#include <sys/types.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <unistd.h>

#define LOG_TAG "muyu_mslgd"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

static const char *kRootfs = "/data/vendor/rootfs";
static const char *kRdpDir = "/dev/msl/rdp";
static const char *kShmDir = "/dev/shm";
static const char *kRdpSock = "/dev/msl/rdp/rdp_socket";
static const char *kCtlSock = "/dev/msl/rdp/.propctl";
static const char *kMslgLabel = "u:object_r:mslg_file:s0";

static pid_t g_mslg_pid = -1;
static uid_t g_app_uid = 7100;
static uid_t g_launcher_uid = static_cast<uid_t>(-1);
static uid_t g_rdp_uid = static_cast<uid_t>(-1);
static long long g_snap_session = 0;
static pid_t g_snap_pid = 0;
static bool g_snap_active = false;
static int g_desktop_area_width = 0;
static int g_desktop_area_height = 0;

struct DesktopWindowState {
    int task;
    long long session;
    int window;
    pid_t launcher;
    pid_t resize_worker;
    bool maximized;
    bool has_requested_resize;
    bool requested_maximized;
    int viewport_width;
    int viewport_height;
    int task_width;
    int task_height;
    int origin_x;
    int origin_y;
    pid_t move_worker;
};

static DesktopWindowState g_desktop_windows[16];

static bool launcher_alive(pid_t pid) {
    return pid > 0 && (kill(pid, 0) == 0 || errno == EPERM);
}

static DesktopWindowState *find_desktop_window(int task) {
    for (auto &entry : g_desktop_windows) {
        if (entry.task == task && launcher_alive(entry.launcher)) return &entry;
    }
    return nullptr;
}

static char g_desktop_state[12] = "unknown";
static char g_wps_titles[2048] = {0};
static int64_t g_last_maximize_ms = 0;

static int64_t monotonic_ms() {
    struct timespec ts = {};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000LL + (ts.tv_nsec / 1000000LL);
}

static constexpr int kMaxMwSubs = 16;
struct ViewportSubscriber {
    int fd;
    pid_t rail_pid;
};
static ViewportSubscriber g_mw_subs[kMaxMwSubs];
static int g_mw_sub_count = 0;
static int g_sysui_fd = -1;

static bool is_systemui_peer(int client) {
    struct ucred peer = {};
    socklen_t len = sizeof(peer);
    if (getsockopt(client, SOL_SOCKET, SO_PEERCRED, &peer, &len) != 0 || peer.pid <= 0) {
        return false;
    }
    char path[64], cmdline[128] = {0};
    snprintf(path, sizeof(path), "/proc/%d/cmdline", peer.pid);
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    ssize_t n = read(fd, cmdline, sizeof(cmdline) - 1);
    close(fd);
    return n > 0 && strcmp(cmdline, "com.android.systemui") == 0;
}

static bool send_sysui_line(const char *msg, bool allow_drop) {
    if (g_sysui_fd < 0 || !msg) return false;
    size_t n = strlen(msg);
    if (n == 0) return false;
    ssize_t sent = send(g_sysui_fd, msg, n, MSG_NOSIGNAL | MSG_DONTWAIT);
    if (sent == static_cast<ssize_t>(n)) return true;
    if (sent < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
        if (allow_drop) return true;
        sent = send(g_sysui_fd, msg, n, MSG_NOSIGNAL);
        if (sent == static_cast<ssize_t>(n)) return true;
    }
    LOGW("SystemUI drag socket disconnected (errno=%d); closing", errno);
    close(g_sysui_fd);
    g_sysui_fd = -1;
    return false;
}

static bool forward_sysui_drag(const char *verb, int task, int dx, int dy) {
    if (g_sysui_fd < 0) return false;
    char msg[96];
    int n = snprintf(msg, sizeof(msg), "%s %d %d %d\n", verb, task, dx, dy);
    if (n <= 0) return false;
    return send_sysui_line(msg, strcmp(verb, "DRAG_MOVE") == 0);
}
static char g_mw_size[24] = "";

static int64_t g_last_uid_refresh_ms = 0;

static uid_t lookup_package_uid(const char *pkg) {
    FILE *fp = fopen("/data/system/packages.list", "r");
    if (!fp) return static_cast<uid_t>(-1);
    char line[512];
    size_t pkg_len = strlen(pkg);
    uid_t found = static_cast<uid_t>(-1);
    while (fgets(line, sizeof(line), fp)) {
        if (strncmp(line, pkg, pkg_len) == 0 && (line[pkg_len] == ' ' || line[pkg_len] == '\t')) {
            char *end = nullptr;
            unsigned long uid = strtoul(line + pkg_len + 1, &end, 10);
            if (end && end != line + pkg_len + 1 && uid >= 10000 && uid < static_cast<uid_t>(-1)) {
                found = static_cast<uid_t>(uid);
                break;
            }
        }
    }
    fclose(fp);
    return found;
}

static void refresh_trusted_uids(bool force) {
    int64_t now = monotonic_ms();
    if (!force && g_launcher_uid != static_cast<uid_t>(-1) && g_rdp_uid != static_cast<uid_t>(-1)) {
        return;
    }
    if (force && g_last_uid_refresh_ms > 0 && (now - g_last_uid_refresh_ms) < 1000) {
        return;
    }
    g_last_uid_refresh_ms = now;
    uid_t l = lookup_package_uid("com.xiaomi.wpslauncher");
    uid_t r = lookup_package_uid("com.xiaomi.mslgrdp");
    if (l != static_cast<uid_t>(-1) && l != g_launcher_uid) {
        g_launcher_uid = l;
        LOGI("Resolved com.xiaomi.wpslauncher uid=%u from packages.list", g_launcher_uid);
    }
    if (r != static_cast<uid_t>(-1) && r != g_rdp_uid) {
        g_rdp_uid = r;
        LOGI("Resolved com.xiaomi.mslgrdp uid=%u from packages.list", g_rdp_uid);
    }
}

static bool peer_with_uid(int client, uid_t &uid_ref, pid_t *pid) {
    struct ucred peer = {};
    socklen_t len = sizeof(peer);
    if (getsockopt(client, SOL_SOCKET, SO_PEERCRED, &peer, &len) != 0) return false;
    if (uid_ref == static_cast<uid_t>(-1) || peer.uid != uid_ref) {
        refresh_trusted_uids(true);
    }
    if (uid_ref == static_cast<uid_t>(-1) || peer.uid != uid_ref) return false;
    *pid = peer.pid;
    return true;
}

static bool send_viewport_line(int fd, const char *line) {
    size_t size = strlen(line);
    return send(fd, line, size, MSG_NOSIGNAL | MSG_DONTWAIT) == static_cast<ssize_t>(size);
}

static void broadcast_workarea() {
    const char *size = g_snap_active ? "0x0" : g_mw_size;
    if (!size[0]) return;
    char msg[32];
    snprintf(msg, sizeof(msg), "%s\n", size);
    int keep = 0;
    for (int i = 0; i < g_mw_sub_count; ++i) {
        auto sub = g_mw_subs[i];
        if (send_viewport_line(sub.fd, msg)) {
            g_mw_subs[keep++] = sub;
        } else {
            close(sub.fd);
        }
    }
    g_mw_sub_count = keep;
}

static bool store_workarea(const char *value) {
    int width, height;
    char extra;
    if (sscanf(value, "%4dx%4d%c", &width, &height, &extra) != 2
            || width < 320 || width > 8192 || height < 240 || height > 8192) return false;
    snprintf(g_mw_size, sizeof(g_mw_size), "%dx%d", width, height);
    if (!g_snap_active) broadcast_workarea();
    return true;
}

static void add_mw_subscriber(int fd, pid_t rail_pid) {
    if (g_mw_sub_count >= kMaxMwSubs) {
        close(g_mw_subs[0].fd);
        memmove(&g_mw_subs[0], &g_mw_subs[1], sizeof(g_mw_subs[0]) * (kMaxMwSubs - 1));
        --g_mw_sub_count;
    }
    const char *size = g_snap_active ? "0x0" : g_mw_size;
    char msg[32];
    snprintf(msg, sizeof(msg), "%s\n", size);
    if (size[0] && !send_viewport_line(fd, msg)) {
        close(fd);
        return;
    }
    g_mw_subs[g_mw_sub_count++] = {fd, rail_pid};
}

static void update_snap_mode() {
    bool active = false;
    bool connected = false;
    for (int i = 0; i < g_mw_sub_count; ++i) {
        if (g_mw_subs[i].rail_pid != 0 && g_mw_subs[i].rail_pid == g_snap_pid) {
            connected = true;
            break;
        }
    }
    if (connected && g_snap_session != 0 && launcher_alive(g_snap_pid)) {
        for (const auto &entry : g_desktop_windows) {
            if (entry.session == g_snap_session && entry.viewport_width && launcher_alive(entry.launcher)) {
                active = true;
                break;
            }
        }
    }
    if (g_snap_active == active) return;
    g_snap_active = active;
    g_desktop_area_width = 0;
    g_desktop_area_height = 0;
    // RAIL Snap fits each document. The legacy X11 monitor must discard its global viewport.
    if (!active && !g_mw_size[0]) return;
    broadcast_workarea();
}

static bool is_maximized_viewport(const DesktopWindowState &entry);

static bool route_viewport(const DesktopWindowState &entry, bool needs_resize) {
    if (entry.session != g_snap_session || !entry.viewport_width) return false;
    int active_windows = 0;
    for (const auto &slot : g_desktop_windows) {
        if (slot.session == g_snap_session && slot.viewport_width && launcher_alive(slot.launcher)) {
            ++active_windows;
        }
    }
    const bool maximized = entry.has_requested_resize ? entry.requested_maximized : entry.maximized;
    const bool same_area = entry.viewport_width == g_desktop_area_width
            && entry.viewport_height == g_desktop_area_height;
    const bool update_area = active_windows <= 1 && needs_resize && maximized
            && !same_area && is_maximized_viewport(entry);

    char msg[96] = "";
    if (update_area) {
        snprintf(msg, sizeof(msg), "WORKAREA %lld %d %d\n",
                 entry.session, entry.viewport_width, entry.viewport_height);
    } else if (needs_resize && !(maximized && is_maximized_viewport(entry)) && !(active_windows <= 1 && maximized && same_area)) {
        const char *verb = (entry.maximized && !is_maximized_viewport(entry)) ? "RESTORE_SNAP" : "SNAP";
        if (entry.origin_x != 0 || entry.origin_y != 0) {
            snprintf(msg, sizeof(msg), "%s %lld %d %d %d %d %d\n",
                     verb, entry.session, entry.window, entry.origin_x, entry.origin_y,
                     entry.viewport_width, entry.viewport_height);
        } else {
            snprintf(msg, sizeof(msg), "%s %lld %d %d %d\n",
                     verb, entry.session, entry.window, entry.viewport_width, entry.viewport_height);
        }
    }
    for (int i = g_mw_sub_count - 1; i >= 0; --i) {
        const auto &sub = g_mw_subs[i];
        if (sub.rail_pid != g_snap_pid) continue;
        if (!msg[0] || send_viewport_line(sub.fd, msg)) {
            if (update_area) {
                g_desktop_area_width = entry.viewport_width;
                g_desktop_area_height = entry.viewport_height;
            }
            return true;
        }
        close(sub.fd);
        --g_mw_sub_count;
        memmove(&g_mw_subs[i], &g_mw_subs[i + 1],
                (g_mw_sub_count - i) * sizeof(g_mw_subs[0]));
    }
    update_snap_mode();
    return false;
}

static bool handle_rail_session(int client, const char *args) {
    pid_t pid;
    long long session;
    char extra;
    if (!peer_with_uid(client, g_rdp_uid, &pid)
            || sscanf(args, "%20lld %c", &session, &extra) != 1) return false;
    if (session == 0) {
        if (g_snap_pid != pid) return true;
        g_snap_pid = 0;
        g_snap_session = 0;
    } else {
        if (g_snap_pid != pid || g_snap_session != session) {
            g_desktop_area_width = 0;
            g_desktop_area_height = 0;
        }
        g_snap_pid = pid;
        g_snap_session = session;
    }
    update_snap_mode();
    return true;
}

static void reap_children() {
    int status = 0;
    pid_t p;
    while ((p = waitpid(-1, &status, WNOHANG)) > 0) {
        if (p == g_mslg_pid) {
            LOGI("MSLGd child pid=%d exited (status=%d)", p, status);
            g_mslg_pid = -1;
        }
    }
}

static void run_cmd(const char *cmd) {
    int rc = system(cmd);
    (void)rc;
}

static void set_prop(const char *key, const char *val) {
    if (__system_property_set(key, val) != 0) {
        char cmd[512];
        snprintf(cmd, sizeof(cmd), "/system/bin/setprop '%s' '%s'", key, val);
        run_cmd(cmd);
    }
}

static void get_prop(const char *key, char *out, size_t out_sz) {
    char buf[PROP_VALUE_MAX] = {0};
    __system_property_get(key, buf);
    strncpy(out, buf, out_sz - 1);
    out[out_sz - 1] = '\0';
}

static bool is_valid_ipv4(const char *s) {
    if (!s || !s[0]) return false;
    int a = -1, b = -1, c = -1, d = -1;
    char extra = 0;
    if (sscanf(s, "%d.%d.%d.%d%c", &a, &b, &c, &d, &extra) != 4) return false;
    if (a < 1 || a > 254 || b < 0 || b > 255 || c < 0 || c > 255 || d < 0 || d > 255) return false;
    if (a == 127) return false;
    return true;
}

static void sync_dns() {
    char hosts_path[256];
    snprintf(hosts_path, sizeof(hosts_path), "%s/etc/hosts", kRootfs);
    if (FILE *hf = fopen(hosts_path, "w")) {
        fprintf(hf, "127.0.0.1 localhost localhost.wbridge.wps.cn\n");
        fclose(hf);
        chmod(hosts_path, 0644);
    }

    char dns_list[4][64];
    int dns_count = 0;
    auto add_dns = [&](const char *ip) {
        if (!is_valid_ipv4(ip) || dns_count >= 4) return;
        for (int i = 0; i < dns_count; ++i) {
            if (strcmp(dns_list[i], ip) == 0) return;
        }
        strncpy(dns_list[dns_count], ip, sizeof(dns_list[0]) - 1);
        dns_list[dns_count][sizeof(dns_list[0]) - 1] = '\0';
        dns_count++;
    };

    // Android 17 leaves net.dns1/net.dns2 empty; read active IPv4 DNS from dumpsys connectivity.
    if (FILE *p = popen("/system/bin/dumpsys connectivity 2>/dev/null", "r")) {
        char line[4096];
        while (fgets(line, sizeof(line), p) && dns_count < 4) {
            if (!strstr(line, "VALIDATED")) continue;
            const char *pos = strstr(line, "DnsAddresses: [");
            if (!pos) continue;
            pos += strlen("DnsAddresses: [");
            const char *end = strchr(pos, ']');
            if (!end) continue;
            char copy[512];
            size_t len = static_cast<size_t>(end - pos);
            if (len >= sizeof(copy)) len = sizeof(copy) - 1;
            memcpy(copy, pos, len);
            copy[len] = '\0';
            char *save = nullptr;
            for (char *tok = strtok_r(copy, ", ", &save); tok; tok = strtok_r(nullptr, ", ", &save)) {
                while (*tok == '/' || *tok == ' ') tok++;
                add_dns(tok);
            }
        }
        pclose(p);
    }

    char d1[PROP_VALUE_MAX], d2[PROP_VALUE_MAX];
    get_prop("net.dns1", d1, sizeof(d1));
    get_prop("net.dns2", d2, sizeof(d2));
    add_dns(d1);
    add_dns(d2);

    char path[256];
    snprintf(path, sizeof(path), "%s/etc/resolv.conf", kRootfs);
    FILE *f = fopen(path, "w");
    if (!f) return;
    fprintf(f, "options timeout:2 attempts:2\n");
    if (dns_count > 0) {
        // Prefer active Wi-Fi/cellular DNS without appending 8.8.8.8/1.1.1.1 so CEF does not
        // auto-upgrade to IPv6 DoH and stall cold-start Sign-In page loads.
        for (int i = 0; i < dns_count; ++i) {
            fprintf(f, "nameserver %s\n", dns_list[i]);
        }
    } else {
        fprintf(f, "nameserver 8.8.8.8\nnameserver 1.1.1.1\n");
    }
    fclose(f);
    chmod(path, 0644);
}

static void ensure_mslg_labels() {
    chmod(kShmDir, 0777);
    chmod("/dev/msl", 0777);
    chmod(kRdpDir, 0777);
    char cmd[256];
    snprintf(cmd, sizeof(cmd), "/system/bin/chcon -R %s /dev/shm /dev/msl 2>/dev/null", kMslgLabel);
    run_cmd(cmd);
}

static bool is_mounted(const char *target) {
    FILE *f = fopen("/proc/mounts", "r");
    if (!f) return false;
    char line[1024];
    char needle[256];
    snprintf(needle, sizeof(needle), " %s ", target);
    bool found = false;
    while (fgets(line, sizeof(line), f)) {
        if (strstr(line, needle) != nullptr) {
            found = true;
            break;
        }
    }
    fclose(f);
    return found;
}

static void ensure_tablet_mounts() {
    if (access("/data/media/0/Android", F_OK) == 0 && !is_mounted("/data/vendor/rootfs/tablet")) {
        run_cmd("mount --rbind /data/media/0 /data/vendor/rootfs/tablet 2>/dev/null");
        run_cmd("mount --make-rslave /data/vendor/rootfs/tablet 2>/dev/null");
        run_cmd("mount --bind /data/vendor/rootfs/Android /data/vendor/rootfs/tablet/Android 2>/dev/null");
    }
    if (!is_mounted("/data/vendor/rootfs/home/xiaomi/.fonts")) {
        run_cmd("mkdir -p /data/vendor/rootfs/home/xiaomi/.fonts");
        if (access("/data/media/0/HyperEngine/fonts", F_OK) == 0) {
            run_cmd("mount --rbind /data/media/0/HyperEngine/fonts /data/vendor/rootfs/home/xiaomi/.fonts 2>/dev/null");
            run_cmd("mount --make-rslave /data/vendor/rootfs/home/xiaomi/.fonts 2>/dev/null");
        } else if (access("/system/fonts", F_OK) == 0) {
            run_cmd("mount --bind /system/fonts /data/vendor/rootfs/home/xiaomi/.fonts 2>/dev/null");
            run_cmd("mount --make-rslave /data/vendor/rootfs/home/xiaomi/.fonts 2>/dev/null");
            run_cmd("mount -o remount,bind,ro /data/vendor/rootfs/home/xiaomi/.fonts 2>/dev/null");
        }
    }
}

static int find_chroot_pids(pid_t *out, int max_out) {
    int count = 0;
    DIR *d = opendir("/proc");
    if (!d) return 0;
    struct dirent *de;
    char linkpath[128], target[256];
    pid_t self = getpid();
    while ((de = readdir(d)) != nullptr && count < max_out) {
        if (de->d_name[0] < '0' || de->d_name[0] > '9') continue;
        pid_t pid = atoi(de->d_name);
        if (pid <= 1 || pid == self) continue;
        snprintf(linkpath, sizeof(linkpath), "/proc/%d/root", pid);
        ssize_t n = readlink(linkpath, target, sizeof(target) - 1);
        if (n > 0) {
            target[n] = '\0';
            if (strcmp(target, kRootfs) == 0) {
                out[count++] = pid;
            }
        }
    }
    closedir(d);
    return count;
}

static bool is_mslgd_alive() {
    reap_children();
    if (g_mslg_pid > 0 && kill(g_mslg_pid, 0) == 0) return true;
    pid_t pids[128];
    int n = find_chroot_pids(pids, 128);
    for (int i = 0; i < n; ++i) {
        char cmdp[128], buf[256] = {0};
        snprintf(cmdp, sizeof(cmdp), "/proc/%d/comm", pids[i]);
        FILE *f = fopen(cmdp, "r");
        if (f) {
            if (fgets(buf, sizeof(buf), f) && strncmp(buf, "MSLGd", 5) == 0) {
                fclose(f);
                return true;
            }
            fclose(f);
        }
    }
    return false;
}

static void stop_mslgd() {
    LOGI("Stopping MSLGd container processes...");
    if (g_mslg_pid > 0) {
        kill(-g_mslg_pid, SIGTERM);
        kill(g_mslg_pid, SIGTERM);
    }
    pid_t pids[128];
    int n = find_chroot_pids(pids, 128);
    for (int i = 0; i < n; ++i) kill(pids[i], SIGTERM);

    for (int i = 0; i < 12; ++i) {
        usleep(100000);
        reap_children();
        if (find_chroot_pids(pids, 128) == 0) break;
    }
    n = find_chroot_pids(pids, 128);
    for (int i = 0; i < n; ++i) {
        LOGW("Force killing leftover chroot pid=%d", pids[i]);
        kill(pids[i], SIGKILL);
    }
    usleep(100000);
    reap_children();
    g_mslg_pid = -1;
    strcpy(g_desktop_state, "unknown");
    g_wps_titles[0] = '\0';
    g_snap_session = 0;
    g_snap_pid = 0;
    g_snap_active = false;
    g_desktop_area_width = 0;
    g_desktop_area_height = 0;
    memset(g_desktop_windows, 0, sizeof(g_desktop_windows));

    unlink(kRdpSock);
    run_cmd("rm -rf /dev/shm/weston* /dev/shm/pulse* /data/vendor/rootfs/tmp/.X11-unix/* /data/vendor/rootfs/mnt/mslg/runtime-dir/* 2>/dev/null");
    LOGI("MSLGd container stopped cleanly.");
}

static void start_mslgd() {
    char cmd[256];
    ensure_tablet_mounts();
    if (is_mslgd_alive() && access(kRdpSock, F_OK) == 0) {
        chmod(kRdpSock, 0777);
        snprintf(cmd, sizeof(cmd), "/system/bin/chcon %s %s 2>/dev/null", kMslgLabel, kRdpSock);
        run_cmd(cmd);
        LOGI("MSLGd already alive and rdp_socket present");
        return;
    }

    stop_mslgd();
    sync_dns();
    ensure_tablet_mounts();
    ensure_mslg_labels();

    char chown_cmd[512];
    snprintf(chown_cmd, sizeof(chown_cmd),
             "rm -rf /data/vendor/rootfs/home/xiaomi/core; "
             "mkdir -p /data/vendor/rootfs/mnt/mslg/runtime-dir /data/vendor/rootfs/mnt/mslg/.X11-unix /data/vendor/rootfs/mnt/mslg/dumps; "
             "chown -R %u:%u /dev/shm /data/vendor/rootfs/mnt/mslg /data/vendor/rootfs/home/xiaomi/.config /data/vendor/rootfs/home/xiaomi/.local 2>/dev/null; "
             "chmod 0777 /dev/shm /dev/msl/rdp /data/vendor/rootfs/mnt/mslg /data/vendor/rootfs/mnt/mslg/runtime-dir /data/vendor/rootfs/mnt/mslg/.X11-unix 2>/dev/null",
             g_app_uid, g_app_uid);
    run_cmd(chown_cmd);

    pid_t pid = fork();
    if (pid == 0) {
        setsid();
        int logfd = open("/data/adb/muyu_mslgd_container.log", O_WRONLY | O_CREAT | O_TRUNC, 0644);
        if (logfd >= 0) {
            dup2(logfd, STDOUT_FILENO);
            dup2(logfd, STDERR_FILENO);
            close(logfd);
        }
        int nullfd = open("/dev/null", O_RDONLY);
        if (nullfd >= 0) {
            dup2(nullfd, STDIN_FILENO);
            close(nullfd);
        }
        setenv("TMPDIR", "/dev/msl/rdp", 1);
        // Xiaomi's Weston has Snap support but leaves it disabled by default.
        setenv("WESTON_RDP_WINDOW_SNAP_ARRANGE", "true", 1);
        // Scale WPS Office PC UI from 250% (240 DPI) to 175% (168 DPI) so Home/Recent
        // and front-page cards fit cleanly inside freeform windows without horizontal clipping.
        setenv("WPS_FORCED_DPI", "168", 1);
        setenv("QT_FONT_DPI", "168", 1);
        setenv("QTWEBENGINE_CHROMIUM_FLAGS", "--force-device-scale-factor=1.75", 1);
        setenv("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin", 1);
        gid_t sup_gids[] = {1023, 3003, 9997, 7100};
        setgroups(4, sup_gids);
        execl("/vendor/bin/chroot", "chroot", kRootfs, "/bin/MSLGd", nullptr);
        execl("/system/bin/chroot", "chroot", kRootfs, "/bin/MSLGd", nullptr);
        _exit(127);
    }
    if (pid > 0) {
        g_mslg_pid = pid;
        LOGI("Started MSLGd pid=%d, waiting for rdp_socket...", pid);
        for (int i = 0; i < 60; ++i) {
            if (access(kRdpSock, F_OK) == 0) {
                chmod(kRdpSock, 0777);
                snprintf(cmd, sizeof(cmd), "/system/bin/chcon %s %s 2>/dev/null", kMslgLabel, kRdpSock);
                run_cmd(cmd);
                LOGI("rdp_socket ready after %d ms!", i * 100);
            // Sync X11 RESOURCE_MANAGER Xft.dpi to 168 (175%) once Xwayland/rdprail-shell initializes
            // so embedded CEF/Chromium dialogs (Welcome Login) match WPS_FORCED_DPI=168.
            pid_t dpi_pid = fork();
            if (dpi_pid == 0) {
                setsid();
                setenv("HOME", "/home/xiaomi", 1);
                setenv("DISPLAY", ":0", 1);
                setenv("PATH", "/usr/sbin:/usr/bin:/sbin:/bin", 1);
                const char *dpi_cmd =
                    "i=0; while [ $i -lt 100 ]; do "
                    "  [ -S /tmp/.X11-unix/X0 ] && break; sleep 0.15; i=$((i+1)); "
                    "done; "
                    "for d in 0.1 0.3 0.6 1.0 1.5 2.0; do "
                    "  sleep $d; printf 'Xft.dpi:\t168\n' | /usr/bin/xrdb -merge >/dev/null 2>&1; "
                    "done";
                execl("/vendor/bin/chroot", "chroot", kRootfs, "/usr/bin/setpriv",
                      "--reuid=7100", "--regid=1023", "--clear-groups",
                      "/bin/sh", "-c", dpi_cmd, nullptr);
                execl("/system/bin/chroot", "chroot", kRootfs, "/usr/bin/setpriv",
                      "--reuid=7100", "--regid=1023", "--clear-groups",
                      "/bin/sh", "-c", dpi_cmd, nullptr);
                _exit(0);
            }
                break;
            }
            usleep(100000);
        }
        snprintf(cmd, sizeof(cmd), "/system/bin/chcon -R %s /dev/shm /dev/msl/rdp 2>/dev/null", kMslgLabel);
        run_cmd(cmd);
        // The monitor runs as the container user, with read access to Xwayland.
        if (fork() == 0) {
            execl("/system/bin/chroot", "chroot", kRootfs, "/usr/bin/setpriv",
                  "--reuid=7100", "--regid=1023", "--clear-groups", "/usr/bin/python3",
                  "/etc/muyu-wps-desktop-window.py", nullptr);
            _exit(127);
        }
    } else {
        LOGW("fork() failed: %s", strerror(errno));
    }
}

struct Bounds {
    int left, top, right, bottom;

    int width() const { return right - left; }
    int height() const { return bottom - top; }

    bool operator==(const Bounds &other) const {
        return left == other.left && top == other.top && right == other.right && bottom == other.bottom;
    }
};

static bool parse_bounds(const char *text, Bounds *out) {
    return text != nullptr && sscanf(text, "[%d,%d][%d,%d]",
            &out->left, &out->top, &out->right, &out->bottom) == 4
            && out->width() >= 320 && out->height() >= 240;
}

static int select_wps_desktop_task(FILE *tasks, int wanted_task, Bounds *current, Bounds *work_area) {
    int selected = -1;
    bool primary_display = false;
    bool freeform = false;
    Bounds desk = {};
    char line[4096];
    while (fgets(line, sizeof(line), tasks) != nullptr) {
        const char *bounds = strstr(line, "bounds=");
        if (bounds != nullptr) bounds += strlen("bounds=");
        if (strncmp(line, "RootTask ", 9) == 0) {
            freeform = false;
            primary_display = strstr(line, " displayId=0 ") != nullptr && parse_bounds(bounds, &desk);
            continue;
        }
        if (strstr(line, "mWindowingMode=freeform") != nullptr) freeform = true;

        int id;
        char component[256];
        Bounds task_bounds;
        constexpr char visible_flag[] = " visible=true";
        const char *visible = strstr(line, visible_flag);
        if (primary_display && freeform && sscanf(line, " taskId=%d: %255s", &id, component) == 2
                && (wanted_task == 0 || id == wanted_task)
                && visible != nullptr && strchr(" \r\n", visible[sizeof(visible_flag) - 1]) != nullptr
                && strcmp(component, "com.xiaomi.wpslauncher/"
                           "com.xiaomi.mslglibrary.presentation.LinuxVirtualActivity") == 0
                && parse_bounds(bounds, &task_bounds)) {
            if (selected != -1) return -1;
            selected = id;
            *current = task_bounds;
            *work_area = desk;
        }
    }
    return selected;
}

static int find_wps_desktop_task(int wanted_task, Bounds *current, Bounds *work_area) {
    FILE *tasks = popen("/system/bin/cmd activity stack list 2>&1", "r");
    if (tasks == nullptr) return -1;
    int task = select_wps_desktop_task(tasks, wanted_task, current, work_area);
    int status = pclose(tasks);
    if (status != 0) {
        LOGW("Android task query failed (wait status=%d)", status);
        return -1;
    }
    return task;
}

static void exclude_system_bars(Bounds *work_area) {
    static int s_cached_raw_w = 0;
    static int s_cached_raw_h = 0;
    static int s_cached_top = 0;
    static int s_cached_bottom = 0;
    const int raw_w = work_area->width();
    const int raw_h = work_area->height();
    if (raw_w == s_cached_raw_w && raw_h == s_cached_raw_h && s_cached_bottom > s_cached_top) {
        if (s_cached_top > work_area->top && s_cached_top < work_area->bottom) {
            work_area->top = s_cached_top;
        }
        if (s_cached_bottom < work_area->bottom && s_cached_bottom > work_area->top) {
            work_area->bottom = s_cached_bottom;
        }
        return;
    }
    FILE *display = popen("/system/bin/dumpsys window displays 2>&1", "r");
    if (display == nullptr) return;
    char line[4096];
    while (fgets(line, sizeof(line), display) != nullptr) {
        const char *frame = strstr(line, " frame=[");
        if (frame == nullptr || strstr(line, " visible=true") == nullptr) continue;
        if (strstr(line, " type=statusBars ") == nullptr && strstr(line, " type=navigationBars ") == nullptr) {
            continue;
        }
        Bounds bar;
        if (sscanf(frame, " frame=[%d,%d][%d,%d]", &bar.left, &bar.top, &bar.right, &bar.bottom) != 4) {
            continue;
        }
        if (strstr(line, " sideHint=TOP") != nullptr && bar.top <= work_area->top
                && bar.bottom > work_area->top && bar.bottom < work_area->bottom) {
            work_area->top = bar.bottom;
        }
        if (strstr(line, " sideHint=BOTTOM") != nullptr && bar.bottom >= work_area->bottom
                && bar.top < work_area->bottom && bar.top > work_area->top) {
            work_area->bottom = bar.top;
        }
    }
    pclose(display);
    s_cached_raw_w = raw_w;
    s_cached_raw_h = raw_h;
    s_cached_top = work_area->top;
    s_cached_bottom = work_area->bottom;
}

static bool is_maximized_viewport(const DesktopWindowState &entry) {
    // Match WMShell's actual desktop work area before touching the session-wide RAIL area.
    // A restored document owns only its surface geometry, even while a maximize is pending.
    Bounds current, work_area;
    if (find_wps_desktop_task(entry.task, &current, &work_area) != entry.task) return false;
    exclude_system_bars(&work_area);
    return current == work_area && entry.task_width == current.width()
            && entry.task_height == current.height();
}

static pid_t resize_wps_desktop(int wanted_task, bool maximize) {
    pid_t worker = fork();
    if (worker != 0) return worker;

    Bounds current, target;
    int task = find_wps_desktop_task(wanted_task, &current, &target);
    for (int attempt = 0; task < 0 && attempt < 3; ++attempt) {
        usleep(120000);
        task = find_wps_desktop_task(wanted_task, &current, &target);
    }
    if (task < 0) {
        LOGI("No unique visible WPS freeform task for desktop state change");
        _exit(0);
    }
    exclude_system_bars(&target);
    char saved_file[64];
    snprintf(saved_file, sizeof(saved_file), "/dev/.muyu_wps_restore_bounds.%d", task);
    if (maximize) {
        if (current == target) _exit(0);
        int fd = open(saved_file, O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW, 0600);
        FILE *saved = fd >= 0 ? fdopen(fd, "w") : nullptr;
        if (fd >= 0 && saved == nullptr) close(fd);
        if (saved != nullptr) {
            fprintf(saved, "%d %d %d %d %d\n", task,
                    current.left, current.top, current.right, current.bottom);
            fclose(saved);
        }
    } else {
        Bounds restore;
        int old_task;
        FILE *saved = fopen(saved_file, "r");
        bool valid = saved != nullptr && fscanf(saved, "%d %d %d %d %d", &old_task,
                &restore.left, &restore.top, &restore.right, &restore.bottom) == 5
                && old_task == task && restore.left >= target.left && restore.top >= target.top
                && restore.right <= target.right && restore.bottom <= target.bottom
                && restore.width() >= 320 && restore.height() >= 240;
        if (saved != nullptr) fclose(saved);
        unlink(saved_file);
        if (valid) {
            target = restore;
        } else {
            int horizontal = target.width() / 8;
            int vertical = target.height() / 8;
            target.left += horizontal;
            target.right -= horizontal;
            target.top += vertical;
            target.bottom -= vertical;
        }
    }

    char args[5][16];
    snprintf(args[0], sizeof(args[0]), "%d", task);
    snprintf(args[1], sizeof(args[1]), "%d", target.left);
    snprintf(args[2], sizeof(args[2]), "%d", target.top);
    snprintf(args[3], sizeof(args[3]), "%d", target.right);
    snprintf(args[4], sizeof(args[4]), "%d", target.bottom);
    LOGI("%s Android WPS desktop task %d to %d,%d-%d,%d", maximize ? "Maximize" : "Restore",
         task, target.left, target.top, target.right, target.bottom);
    if (g_sysui_fd >= 0) {
        char msg[96];
        int n = snprintf(msg, sizeof(msg), "SET_BOUNDS %d %d %d %d %d\n",
                         task, target.left, target.top, target.right, target.bottom);
        if (n > 0 && send(g_sysui_fd, msg, static_cast<size_t>(n), MSG_NOSIGNAL) == n) {
            _exit(0);
        }
    }
    // system_server must be able to use the shell-command file descriptors.
    // The daemon's log in /data/adb is inaccessible to that process.
    int nullfd = open("/dev/null", O_RDWR | O_CLOEXEC);
    if (nullfd < 0) _exit(1);
    dup2(nullfd, STDOUT_FILENO);
    dup2(nullfd, STDERR_FILENO);
    close(nullfd);
    execl("/system/bin/cmd", "cmd", "activity", "task", "resize",
          args[0], args[1], args[2], args[3], args[4], nullptr);
    _exit(127);
}

static bool request_desktop_resize(DesktopWindowState *entry, int task, bool maximize) {
    if (entry != nullptr) {
        if (entry->has_requested_resize && entry->requested_maximized == maximize) return true;
        if (entry->resize_worker > 0 && waitpid(entry->resize_worker, nullptr, WNOHANG) == 0) {
            return false;
        }
    }
    // Warm system bar inset cache in parent once so forked resize workers inherit it without
    // spawning dumpsys window displays on every Maximize/Restore.
    static bool s_bars_warmed = false;
    if (!s_bars_warmed) {
        Bounds cur_tmp, wa_tmp;
        if (find_wps_desktop_task(task, &cur_tmp, &wa_tmp) == task) {
            exclude_system_bars(&wa_tmp);
            s_bars_warmed = true;
        }
    }
    pid_t worker = resize_wps_desktop(task, maximize);
    if (worker < 0) return false;
    if (entry != nullptr) {
        entry->resize_worker = worker;
        entry->has_requested_resize = true;
        entry->requested_maximized = maximize;
    }
    return true;
}

static bool resize_unique_wps_desktop(bool maximize) {
    Bounds current, work_area;
    int task = find_wps_desktop_task(0, &current, &work_area);
    if (task < 0) return true;
    return request_desktop_resize(find_desktop_window(task), task, maximize);
}

static const char *handle_desktop_state(int client, const char *args) {
    pid_t launcher;
    if (!peer_with_uid(client, g_launcher_uid, &launcher)) return "ERR\n";

    int task, window, width = 0, height = 0, needs_resize = 0, state_end = 0;
    int task_width = 0, task_height = 0, origin_x = 0, origin_y = 0;
    long long session;
    char state[8], extra;
    if (sscanf(args, "%9d %20lld %9d %7s%n", &task, &session, &window, state, &state_end) != 4
            || task <= 0 || session == 0 || window <= 0) return "ERR\n";
    if (args[state_end] != '\0') {
        int parsed = sscanf(args + state_end, " %4d %4d %1d %4d %4d %4d %4d %c",
                            &width, &height, &needs_resize, &task_width, &task_height,
                            &origin_x, &origin_y, &extra);
        if ((parsed != 5 && parsed != 7)
                || width < 160 || task_width < width || task_width > 8192
                || height < 120 || task_height < height || task_height > 8192
                || origin_x < 0 || origin_x > 8192 || origin_y < 0 || origin_y > 8192
                || (needs_resize != 0 && needs_resize != 1)) return "ERR\n";
    }

    DesktopWindowState *entry = find_desktop_window(task);
    bool same_window = entry && entry->launcher == launcher
            && entry->session == session && entry->window == window;
    if (strcmp(state, "off") == 0 || strcmp(state, "close") == 0) {
        bool send_close = strcmp(state, "close") == 0;
        if (same_window) *entry = {};
        update_snap_mode();
        if (send_close && session == g_snap_session && window > 0) {
            char cmsg[64];
            snprintf(cmsg, sizeof(cmsg), "CLOSE %lld %d\n", session, window);
            for (int i = g_mw_sub_count - 1; i >= 0; --i) {
                if (g_mw_subs[i].rail_pid == g_snap_pid) {
                    send_viewport_line(g_mw_subs[i].fd, cmsg);
                }
            }
            LOGI("Sent RAIL CLOSE for destroyed modal/popup window %d (task %d)", window, task);
        }
        return "OK\n";
    }
    bool maximize = strcmp(state, "max") == 0;
    if (!maximize && strcmp(state, "restore") != 0) return "ERR\n";

    if (!same_window) {
        if (!entry) {
            for (auto &slot : g_desktop_windows) {
                if (slot.task == 0 || !launcher_alive(slot.launcher)) {
                    entry = &slot;
                    break;
                }
            }
        }
        if (!entry) return "ERR\n";
        *entry = {task, session, window, launcher, 0, maximize, false, false, 0, 0, 0, 0, 0, 0, 0};
        LOGI("Bound PC Frame window %d to Android desktop task %d", window, task);
    } else if (entry->maximized != maximize) {
        int64_t now_ms = monotonic_ms();
        if (!maximize && (now_ms - g_last_maximize_ms) < 900) {
            LOGI("Ignoring transient STATE restore bounce for task %d (%lldms after maximize)",
                 task, static_cast<long long>(now_ms - g_last_maximize_ms));
            return "OK\n";
        }
        if (!request_desktop_resize(entry, task, maximize)) return "ERR\n";
        if (maximize) g_last_maximize_ms = now_ms;
        entry->maximized = maximize;
        // Publish dimensions after the Android task completes this semantic state change.
        return session == g_snap_session ? "DEFER\n" : "OK\n";
    } else if (entry->has_requested_resize
            && (entry->resize_worker <= 0 || waitpid(entry->resize_worker, nullptr, WNOHANG) != 0)) {
        entry->resize_worker = 0;
        entry->has_requested_resize = false;
    }
    entry->viewport_width = width;
    entry->viewport_height = height;
    entry->task_width = task_width;
    entry->task_height = task_height;
    entry->origin_x = origin_x;
    entry->origin_y = origin_y;
    update_snap_mode();
    return route_viewport(*entry, needs_resize != 0) ? "SNAP\n" : "OK\n";
}

static const char *handle_desktop_move(int client, const char *args) {
    pid_t launcher;
    if (!peer_with_uid(client, g_launcher_uid, &launcher)) return "ERR\n";
    int task = 0, dx = 0, dy = 0;
    char extra;
    if (sscanf(args, "%9d %5d %5d %c", &task, &dx, &dy, &extra) != 3
            || task <= 0 || dx < -4096 || dx > 4096 || dy < -4096 || dy > 4096) {
        return "ERR\n";
    }
    if (dx == 0 && dy == 0) return "OK\n";
    DesktopWindowState *entry = find_desktop_window(task);
    if (entry != nullptr && entry->move_worker > 0
            && waitpid(entry->move_worker, nullptr, WNOHANG) == 0) {
        return "BUSY\n";
    }
    pid_t worker = fork();
    if (worker < 0) return "ERR\n";
    if (worker == 0) {
        Bounds current, work_area;
        if (find_wps_desktop_task(task, &current, &work_area) != task) _exit(0);
        exclude_system_bars(&work_area);
        int w = current.width();
        int h = current.height();
        int nl = current.left + dx;
        int nt = current.top + dy;
        if (w >= work_area.width() - 32 && h >= work_area.height() - 32) {
            int rw = (work_area.width() * 3) / 4;
            int rh = (work_area.height() * 3) / 4;
            if (rw >= 640 && rh >= 400) {
                w = rw;
                h = rh;
                nl = work_area.left + (work_area.width() - w) / 2 + dx;
                nt = work_area.top + (dy > 0 ? dy : 0);
            }
        }
        if (nl < work_area.left) nl = work_area.left;
        if (nt < work_area.top) nt = work_area.top;
        if (nl + w > work_area.right) nl = work_area.right - w;
        if (nt + h > work_area.bottom) nt = work_area.bottom - h;
        if (nl < work_area.left) nl = work_area.left;
        if (nt < work_area.top) nt = work_area.top;
        if (nl == current.left && nt == current.top) _exit(0);

        char a0[16], a1[16], a2[16], a3[16], a4[16];
        snprintf(a0, sizeof(a0), "%d", task);
        snprintf(a1, sizeof(a1), "%d", nl);
        snprintf(a2, sizeof(a2), "%d", nt);
        snprintf(a3, sizeof(a3), "%d", nl + w);
        snprintf(a4, sizeof(a4), "%d", nt + h);
        int nullfd = open("/dev/null", O_RDWR | O_CLOEXEC);
        if (nullfd >= 0) {
            dup2(nullfd, STDOUT_FILENO);
            dup2(nullfd, STDERR_FILENO);
            close(nullfd);
        }
        execl("/system/bin/cmd", "cmd", "activity", "task", "resize", a0, a1, a2, a3, a4, nullptr);
        _exit(127);
    }
    if (entry != nullptr) entry->move_worker = worker;
    return "OK\n";
}

static const char *handle_merge_tab(int client, const char *args) {
    pid_t launcher;
    if (!peer_with_uid(client, g_launcher_uid, &launcher)) return "ERR\n";
    int src_task = 0, src_win = 0, src_x = 0, src_y = 0;
    int dst_task = 0, dst_win = 0, dst_x = 0, dst_y = 0;
    long long session = 0;
    char extra;
    if (sscanf(args, "%9d %20lld %9d %4d %4d %9d %9d %4d %4d %c",
               &src_task, &session, &src_win, &src_x, &src_y,
               &dst_task, &dst_win, &dst_x, &dst_y, &extra) != 9
            || src_task <= 0 || dst_task <= 0 || session == 0
            || src_win <= 0 || dst_win <= 0 || src_win == dst_win) {
        return "ERR\n";
    }
    DesktopWindowState *src_entry = find_desktop_window(src_task);
    DesktopWindowState *dst_entry = find_desktop_window(dst_task);
    int src_w = (src_entry && src_entry->viewport_width >= 320) ? src_entry->viewport_width : 1824;
    int src_h = (src_entry && src_entry->viewport_height >= 240) ? src_entry->viewport_height : 1290;
    int dst_w = (dst_entry && dst_entry->viewport_width >= 320) ? dst_entry->viewport_width : 1824;
    int dst_h = (dst_entry && dst_entry->viewport_height >= 240) ? dst_entry->viewport_height : 1290;
    char merge_cmd[96];
    snprintf(merge_cmd, sizeof(merge_cmd), "MERGE_TAB %d %d %d %d\n", src_w, src_h, dst_w, dst_h);

    bool sent_x11 = false;
    for (int i = g_mw_sub_count - 1; i >= 0; --i) {
        const auto &sub = g_mw_subs[i];
        if (sub.rail_pid == 0 && send_viewport_line(sub.fd, merge_cmd)) {
            sent_x11 = true;
        }
    }
    LOGI("MERGE_TAB src(task=%d,win=%d,%dx%d) -> dst(task=%d,win=%d,%dx%d) x11=%d",
         src_task, src_win, src_w, src_h, dst_task, dst_win, dst_w, dst_h, sent_x11);
    return sent_x11 ? "OK\n" : "ERR\n";
}

static bool is_safe_shell_str(const char *s) {
    if (!s) return false;
    for (const char *p = s; *p; ++p) {
        if (*p == '\'' || *p == '"' || *p == ';' || *p == '|' || *p == '&'
                || *p == '`' || *p == '$' || *p == '\n' || *p == '\r') {
            return false;
        }
    }
    return true;
}

static bool is_trusted_prop_peer(int client) {
    struct ucred peer = {};
    socklen_t len = sizeof(peer);
    if (getsockopt(client, SOL_SOCKET, SO_PEERCRED, &peer, &len) != 0) return false;
    if (peer.uid == 0 || peer.uid == g_app_uid) return true;
    if ((g_launcher_uid == static_cast<uid_t>(-1) || peer.uid != g_launcher_uid)
            && (g_rdp_uid == static_cast<uid_t>(-1) || peer.uid != g_rdp_uid)) {
        refresh_trusted_uids(true);
    }
    return (g_launcher_uid != static_cast<uid_t>(-1) && peer.uid == g_launcher_uid)
            || (g_rdp_uid != static_cast<uid_t>(-1) && peer.uid == g_rdp_uid);
}

static void handle_prop(const char *key, const char *val) {
    if (!is_safe_shell_str(key) || !is_safe_shell_str(val)) {
        LOGW("Rejected unsafe propctl key/value");
        return;
    }
    LOGI("CMD: %s = '%s'", key, val);
    set_prop(key, val);

    if (strcmp(key, "sys.mslg.restart") == 0) {
        if (strcmp(val, "1") == 0) {
            start_mslgd();
        } else if (strcmp(val, "0") == 0) {
            stop_mslgd();
        }
    } else if (strcmp(key, "sys.mslg.mounted") == 0) {
        if (strcmp(val, "1") == 0) {
            ensure_tablet_mounts();
            if (!is_mslgd_alive()) {
                start_mslgd();
            }
        }
    } else if (strcmp(key, "sys.mslg.setdns") == 0 && strcmp(val, "1") == 0) {
        sync_dns();
        set_prop("sys.mslg.setdns", "");
    } else if (strcmp(key, "sys.mslg.wps.clearuserdata") == 0 && strcmp(val, "1") == 0) {
        char cmd[512];
        snprintf(cmd, sizeof(cmd),
                 "rm -rf /data/vendor/rootfs/home/xiaomi/.local/share/Kingsoft /data/vendor/rootfs/home/xiaomi/.config/Kingsoft; "
                 "cp -rf /data/vendor/rootfs/root/.config/Kingsoft /data/vendor/rootfs/home/xiaomi/.config/; "
                 "chmod -R 770 /data/vendor/rootfs/home/xiaomi/.config/Kingsoft; "
                 "chown -R %u:%u /data/vendor/rootfs/home/xiaomi/.config/Kingsoft",
                 g_app_uid, g_app_uid);
        run_cmd(cmd);
        set_prop("sys.mslg.wps.clearuserdata", "");
    } else if (strcmp(key, "sys.mslg.attached") == 0 && val[0] != '\0') {
        run_cmd("umount /data/vendor/rootfs/docker_storage 2>/dev/null");
        char cmd[512];
        snprintf(cmd, sizeof(cmd), "mount --rbind '%s' /data/vendor/rootfs/docker_storage 2>/dev/null", val);
        run_cmd(cmd);
    } else if (strcmp(key, "sys.mslg.detached") == 0 && strcmp(val, "1") == 0) {
        run_cmd("umount /data/vendor/rootfs/docker_storage 2>/dev/null");
        set_prop("sys.mslg.detached", "0");
    } else if (strcmp(key, "sys.install.optimg") == 0 && strcmp(val, "kingsoft") == 0) {
        set_prop("sys.mslg.optimg.setup", "");
        set_prop("sys.install.optimg", "null");
    }
}

int main(int argc, char **argv) {
    if (argc >= 2) {
        g_app_uid = static_cast<uid_t>(atoi(argv[1]));
    }
    if (argc >= 3 && argv[2][0] != '\0') {
        char *end = nullptr;
        unsigned long uid = strtoul(argv[2], &end, 10);
        if (*end == '\0' && uid >= 10000 && uid < static_cast<uid_t>(-1)) {
            g_launcher_uid = static_cast<uid_t>(uid);
        }
    }
    if (argc >= 4 && argv[3][0] != '\0') {
        char *end = nullptr;
        unsigned long uid = strtoul(argv[3], &end, 10);
        if (*end == '\0' && uid >= 10000 && uid < static_cast<uid_t>(-1)) {
            g_rdp_uid = static_cast<uid_t>(uid);
        }
    }
    refresh_trusted_uids(false);
    LOGI("muyu_mslgd starting (app_uid=%u launcher_uid=%u rdp_uid=%u)",
         g_app_uid, g_launcher_uid, g_rdp_uid);

    signal(SIGPIPE, SIG_IGN);

    mkdir("/dev/shm", 0777);
    mkdir("/dev/msl", 0777);
    mkdir(kRdpDir, 0777);
    ensure_mslg_labels();

    unlink(kCtlSock);
    int srv = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (srv < 0) {
        LOGW("socket() failed: %s", strerror(errno));
        return 1;
    }

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    strncpy(addr.sun_path, kCtlSock, sizeof(addr.sun_path) - 1);

    if (bind(srv, reinterpret_cast<struct sockaddr *>(&addr), sizeof(addr)) < 0) {
        LOGW("bind(%s) failed: %s", kCtlSock, strerror(errno));
        close(srv);
        return 1;
    }
    chmod(kCtlSock, 0666);
    char chcmd[256];
    snprintf(chcmd, sizeof(chcmd), "/system/bin/chcon %s %s 2>/dev/null", kMslgLabel, kCtlSock);
    run_cmd(chcmd);

    if (listen(srv, 16) < 0) {
        LOGW("listen() failed: %s", strerror(errno));
        close(srv);
        return 1;
    }

    LOGI("Listening on %s (idle 0%% CPU until WPS PC is launched)", kCtlSock);

    for (;;) {
        reap_children();
        int cli = accept4(srv, nullptr, nullptr, SOCK_CLOEXEC);
        if (cli < 0) {
            if (errno == EINTR) continue;
            usleep(100000);
            continue;
        }
        struct timeval cli_tv = {2, 0};
        setsockopt(cli, SOL_SOCKET, SO_RCVTIMEO, &cli_tv, sizeof(cli_tv));
        setsockopt(cli, SOL_SOCKET, SO_SNDTIMEO, &cli_tv, sizeof(cli_tv));
        char buf[2100];
        ssize_t n = read(cli, buf, sizeof(buf) - 1);
        bool keep_open = false;
        if (n > 0) {
            buf[n] = '\0';
            while (n > 0 && (buf[n - 1] == '\n' || buf[n - 1] == '\r')) buf[--n] = '\0';
            update_snap_mode();
            if (strncmp(buf, "DESKTOP ", 8) == 0) {
                const char *reply = handle_desktop_state(cli, buf + 8);
                (void)write(cli, reply, strlen(reply));
            } else if (strcmp(buf, "SUB_SYSUI") == 0) {
                if (is_systemui_peer(cli)) {
                    if (g_sysui_fd >= 0) close(g_sysui_fd);
                    g_sysui_fd = cli;
                    keep_open = true;
                    LOGI("SystemUI subscribed to native SurfaceControl drag channel");
                } else {
                    (void)write(cli, "ERR\n", 4);
                }
            } else if (strncmp(buf, "SET_BOUNDS ", 11) == 0 || strncmp(buf, "SET_BOUNDS_NOW ", 15) == 0) {
                const bool immediate = (strncmp(buf, "SET_BOUNDS_NOW ", 15) == 0);
                const char *verb = immediate ? "SET_BOUNDS_NOW" : "SET_BOUNDS";
                const char *sb_args = immediate ? (buf + 15) : (buf + 11);
                pid_t launcher;
                if (!peer_with_uid(cli, g_launcher_uid, &launcher)) {
                    (void)write(cli, "ERR\n", 4);
                } else {
                    int task = 0, l = 0, t = 0, r = 0, b = 0;
                    char extra;
                    if (sscanf(sb_args, "%9d %5d %5d %5d %5d %c", &task, &l, &t, &r, &b, &extra) == 5
                            && task > 0 && r - l >= 160 && b - t >= 120) {
                        if (DesktopWindowState *sb_entry = find_desktop_window(task)) {
                            sb_entry->has_requested_resize = false;
                        }
                        bool sent = false;
                        if (g_sysui_fd >= 0) {
                            char msg[96];
                            int n = snprintf(msg, sizeof(msg), "%s %d %d %d %d %d\n", verb, task, l, t, r, b);
                            if (n > 0 && send_sysui_line(msg, false)) {
                                sent = true;
                            }
                        }
                        if (!sent) {
                            pid_t worker = fork();
                            if (worker == 0) {
                                char a0[16], a1[16], a2[16], a3[16], a4[16];
                                snprintf(a0, sizeof(a0), "%d", task);
                                snprintf(a1, sizeof(a1), "%d", l);
                                snprintf(a2, sizeof(a2), "%d", t);
                                snprintf(a3, sizeof(a3), "%d", r);
                                snprintf(a4, sizeof(a4), "%d", b);
                                int nullfd = open("/dev/null", O_RDWR | O_CLOEXEC);
                                if (nullfd >= 0) {
                                    dup2(nullfd, STDOUT_FILENO);
                                    dup2(nullfd, STDERR_FILENO);
                                    close(nullfd);
                                }
                                execl("/system/bin/cmd", "cmd", "activity", "task", "resize", a0, a1, a2, a3, a4, nullptr);
                                _exit(127);
                            }
                            sent = (worker > 0);
                        }
                        LOGI("SET_BOUNDS task=%d -> %d,%d-%d,%d ok=%d", task, l, t, r, b, sent);
                        (void)write(cli, sent ? "OK\n" : "ERR\n", sent ? 3 : 4);
                    } else {
                        (void)write(cli, "ERR\n", 4);
                    }
                }
            } else if (strncmp(buf, "RESIZE_TASK ", 12) == 0) {
                pid_t launcher;
                if (!peer_with_uid(cli, g_launcher_uid, &launcher)) {
                    (void)write(cli, "ERR\n", 4);
                } else {
                    int task = 0, w = 0, h = 0;
                    char extra;
                    if (sscanf(buf + 12, "%9d %5d %5d %c", &task, &w, &h, &extra) == 3
                            && task > 0 && w >= 160 && w <= 8192 && h >= 120 && h <= 8192) {
                        if (forward_sysui_drag("RESIZE_TASK", task, w, h)) {
                            (void)write(cli, "SYSUI\n", 6);
                        } else {
                            (void)write(cli, "ERR\n", 4);
                        }
                    } else {
                        (void)write(cli, "ERR\n", 4);
                    }
                }
            } else if (strncmp(buf, "DRAG_START ", 11) == 0
                    || strncmp(buf, "DRAG_MOVE ", 10) == 0
                    || strncmp(buf, "DRAG_END ", 9) == 0) {
                pid_t launcher;
                if (!peer_with_uid(cli, g_launcher_uid, &launcher)) {
                    (void)write(cli, "ERR\n", 4);
                } else {
                    const char *verb = (buf[5] == 'S') ? "DRAG_START"
                                     : (buf[5] == 'M') ? "DRAG_MOVE" : "DRAG_END";
                    const char *args = strchr(buf, ' ') + 1;
                    int task = 0, dx = 0, dy = 0;
                    char extra;
                    if (sscanf(args, "%9d %5d %5d %c", &task, &dx, &dy, &extra) == 3
                            && task > 0 && dx >= -4096 && dx <= 4096 && dy >= -4096 && dy <= 4096) {
                        if (strcmp(verb, "DRAG_START") == 0) {
                            if (DesktopWindowState *drag_entry = find_desktop_window(task)) {
                                if (drag_entry->maximized || drag_entry->has_requested_resize) {
                                    drag_entry->maximized = false;
                                    drag_entry->has_requested_resize = false;
                                    drag_entry->requested_maximized = false;
                                    char saved_file[64];
                                    snprintf(saved_file, sizeof(saved_file), "/dev/.muyu_wps_restore_bounds.%d", task);
                                    unlink(saved_file);
                                }
                            }
                        }
                        if (forward_sysui_drag(verb, task, dx, dy)) {
                            (void)write(cli, "SYSUI\n", 6);
                        } else if (strcmp(verb, "DRAG_END") == 0) {
                            const char *reply = handle_desktop_move(cli, args);
                            (void)write(cli, reply, strlen(reply));
                        } else {
                            (void)write(cli, "OK\n", 3);
                        }
                    } else {
                        (void)write(cli, "ERR\n", 4);
                    }
                }
            } else if (strncmp(buf, "MERGE_TAB ", 10) == 0) {
                const char *reply = handle_merge_tab(cli, buf + 10);
                (void)write(cli, reply, strlen(reply));
            } else if (strncmp(buf, "MOVE ", 5) == 0) {
                const char *reply = handle_desktop_move(cli, buf + 5);
                (void)write(cli, reply, strlen(reply));
            } else if (strncmp(buf, "RAIL ", 5) == 0) {
                const char *reply = handle_rail_session(cli, buf + 5) ? "OK\n" : "ERR\n";
                (void)write(cli, reply, strlen(reply));
            } else if (strcmp(buf, "SUB_MW") == 0) {
                add_mw_subscriber(cli, 0);
                keep_open = true;
            } else if (strcmp(buf, "SUB_RAIL") == 0) {
                pid_t pid;
                if (peer_with_uid(cli, g_rdp_uid, &pid)) {
                    g_desktop_area_width = 0;
                    g_desktop_area_height = 0;
                    add_mw_subscriber(cli, pid);
                    keep_open = true;
                }
            } else if (strcmp(buf, "GET_WPS_TITLES") == 0) {
                char reply[sizeof(g_wps_titles) + 16];
                int rlen = snprintf(reply, sizeof(reply), "TITLES=%s\n", g_wps_titles);
                if (rlen > 0) (void)write(cli, reply, static_cast<size_t>(rlen));
            } else if (strncmp(buf, "GET ", 4) == 0) {
                char val[PROP_VALUE_MAX] = {0};
                if (strcmp(buf + 4, "sys.mslg.mw_size") == 0) {
                    strncpy(val, g_snap_active ? "0x0" : g_mw_size, sizeof(val) - 1);
                } else if (strcmp(buf + 4, "sys.mslg.desktop_state") == 0) {
                    strncpy(val, g_desktop_state, sizeof(val) - 1);
                } else {
                    get_prop(buf + 4, val, sizeof(val));
                }
                char reply[PROP_VALUE_MAX + 16];
                int rlen = snprintf(reply, sizeof(reply), "VAL=%s\n", val);
                if (rlen > 0) (void)write(cli, reply, static_cast<size_t>(rlen));
            } else {
                const char *payload = (strncmp(buf, "SET ", 4) == 0) ? (buf + 4) : buf;
                char *eq = const_cast<char *>(strchr(payload, '='));
                bool ok = true;
                if (eq != nullptr) {
                    *eq = '\0';
                    if (strcmp(payload, "sys.mslg.desktop_state") == 0) {
                        struct ucred peer = {};
                        socklen_t len = sizeof(peer);
                        const char *value = eq + 1;
                        ok = getsockopt(cli, SOL_SOCKET, SO_PEERCRED, &peer, &len) == 0
                                && peer.uid == g_app_uid
                                && (strcmp(value, "maximized") == 0 || strcmp(value, "restored") == 0
                                    || strcmp(value, "unknown") == 0);
                        if (ok && strcmp(value, "unknown") != 0
                                && strcmp(g_desktop_state, value) != 0) {
                            bool want_max = (strcmp(value, "maximized") == 0);
                            int64_t now_ms = monotonic_ms();
                            if (!want_max && strcmp(g_desktop_state, "maximized") == 0
                                    && (now_ms - g_last_maximize_ms) < 900) {
                                LOGI("Ignoring transient WPS maximized -> restored bounce (%lldms after maximize)",
                                     static_cast<long long>(now_ms - g_last_maximize_ms));
                            } else {
                                bool transition = strcmp(g_desktop_state, "unknown") != 0;
                                ok = !transition || resize_unique_wps_desktop(want_max);
                                if (ok) {
                                    if (want_max && transition) {
                                        g_last_maximize_ms = now_ms;
                                    }
                                    LOGI("WPS X11 desktop state %s -> %s", g_desktop_state, value);
                                    strcpy(g_desktop_state, value);
                                }
                            }
                        }
                    } else if (strcmp(payload, "sys.mslg.wps_titles") == 0) {
                        struct ucred peer = {};
                        socklen_t len = sizeof(peer);
                        ok = getsockopt(cli, SOL_SOCKET, SO_PEERCRED, &peer, &len) == 0
                                && (peer.uid == g_app_uid || peer.uid == g_launcher_uid || peer.uid == 0);
                        if (ok) {
                            strncpy(g_wps_titles, eq + 1, sizeof(g_wps_titles) - 1);
                            g_wps_titles[sizeof(g_wps_titles) - 1] = '\0';
                        }
                    } else if (strcmp(payload, "sys.mslg.mw_size") == 0) {
                        ok = is_trusted_prop_peer(cli) && store_workarea(eq + 1);
                    } else if (is_trusted_prop_peer(cli)) {
                        handle_prop(payload, eq + 1);
                    } else {
                        ok = false;
                    }
                }
                const char *reply = ok ? "OK\n" : "ERR\n";
                (void)write(cli, reply, strlen(reply));
            }
        }
        if (!keep_open) {
            close(cli);
        }
    }
    return 0;
}
