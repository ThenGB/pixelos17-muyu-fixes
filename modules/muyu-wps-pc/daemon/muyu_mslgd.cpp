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

#include <string>
#include <vector>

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

static void run_cmd(const std::string &cmd) {
    int rc = system(cmd.c_str());
    (void)rc;
}

static void set_prop(const std::string &key, const std::string &val) {
    if (__system_property_set(key.c_str(), val.c_str()) != 0) {
        run_cmd("/system/bin/setprop '" + key + "' '" + val + "'");
    }
}

static std::string get_prop(const char *key) {
    char buf[PROP_VALUE_MAX] = {0};
    __system_property_get(key, buf);
    return std::string(buf);
}

static void sync_dns() {
    std::string d1 = get_prop("net.dns1");
    std::string d2 = get_prop("net.dns2");
    std::string path = std::string(kRootfs) + "/etc/resolv.conf";
    FILE *f = fopen(path.c_str(), "w");
    if (!f) return;
    if (!d1.empty()) fprintf(f, "nameserver %s\n", d1.c_str());
    if (!d2.empty()) fprintf(f, "nameserver %s\n", d2.c_str());
    fprintf(f, "nameserver 8.8.8.8\nnameserver 1.1.1.1\n");
    fclose(f);
    chmod(path.c_str(), 0644);
}

static void ensure_mslg_labels() {
    chmod(kShmDir, 0777);
    chmod("/dev/msl", 0777);
    chmod(kRdpDir, 0777);
    run_cmd(std::string("/system/bin/chcon -R ") + kMslgLabel + " /dev/shm /dev/msl 2>/dev/null");
}

static bool is_mounted(const char *target) {
    FILE *f = fopen("/proc/mounts", "r");
    if (!f) return false;
    char line[1024];
    bool found = false;
    std::string needle = std::string(" ") + target + " ";
    while (fgets(line, sizeof(line), f)) {
        if (strstr(line, needle.c_str()) != nullptr) {
            found = true;
            break;
        }
    }
    fclose(f);
    return found;
}

static void ensure_tablet_mounts() {
    if (!is_mounted("/data/vendor/rootfs/tablet")) {
        run_cmd("mount --rbind /data/media/0 /data/vendor/rootfs/tablet 2>/dev/null");
        run_cmd("mount --make-rslave /data/vendor/rootfs/tablet 2>/dev/null");
        run_cmd("mount --bind /data/vendor/rootfs/Android /data/vendor/rootfs/tablet/Android 2>/dev/null");
    }
    if (!is_mounted("/data/vendor/rootfs/home/xiaomi/.fonts")) {
        run_cmd("mkdir -p /data/vendor/rootfs/home/xiaomi/.fonts");
        if (access("/data/media/0/HyperEngine/fonts", F_OK) == 0) {
            run_cmd("mount --rbind /data/media/0/HyperEngine/fonts /data/vendor/rootfs/home/xiaomi/.fonts 2>/dev/null");
        } else if (access("/system/fonts", F_OK) == 0) {
            run_cmd("mount --bind /system/fonts /data/vendor/rootfs/home/xiaomi/.fonts 2>/dev/null");
            run_cmd("mount -o remount,bind,ro /data/vendor/rootfs/home/xiaomi/.fonts 2>/dev/null");
        }
    }
}

static std::vector<pid_t> find_chroot_pids() {
    std::vector<pid_t> pids;
    DIR *d = opendir("/proc");
    if (!d) return pids;
    struct dirent *de;
    char linkpath[128], target[256];
    while ((de = readdir(d)) != nullptr) {
        if (de->d_name[0] < '0' || de->d_name[0] > '9') continue;
        pid_t pid = atoi(de->d_name);
        if (pid <= 1 || pid == getpid()) continue;
        snprintf(linkpath, sizeof(linkpath), "/proc/%d/root", pid);
        ssize_t n = readlink(linkpath, target, sizeof(target) - 1);
        if (n > 0) {
            target[n] = '\0';
            if (strcmp(target, kRootfs) == 0) {
                pids.push_back(pid);
            }
        }
    }
    closedir(d);
    return pids;
}

static bool is_mslgd_alive() {
    reap_children();
    if (g_mslg_pid > 0 && kill(g_mslg_pid, 0) == 0) return true;
    auto pids = find_chroot_pids();
    for (pid_t pid : pids) {
        char cmdp[128], buf[256] = {0};
        snprintf(cmdp, sizeof(cmdp), "/proc/%d/comm", pid);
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
    auto pids = find_chroot_pids();
    for (pid_t p : pids) kill(p, SIGTERM);

    for (int i = 0; i < 12; ++i) {
        usleep(100000);
        reap_children();
        if (find_chroot_pids().empty()) break;
    }
    pids = find_chroot_pids();
    for (pid_t p : pids) {
        LOGW("Force killing leftover chroot pid=%d", p);
        kill(p, SIGKILL);
    }
    usleep(100000);
    reap_children();
    g_mslg_pid = -1;

    unlink(kRdpSock);
    run_cmd("rm -rf /dev/shm/weston* /dev/shm/pulse* /data/vendor/rootfs/tmp/.X11-unix/* /data/vendor/rootfs/mnt/mslg/runtime-dir/* 2>/dev/null");
    LOGI("MSLGd container stopped cleanly.");
}

static void start_mslgd() {
    if (is_mslgd_alive() && access(kRdpSock, F_OK) == 0) {
        chmod(kRdpSock, 0777);
        run_cmd(std::string("/system/bin/chcon ") + kMslgLabel + " " + kRdpSock + " 2>/dev/null");
        LOGI("MSLGd already alive and rdp_socket present");
        return;
    }

    stop_mslgd();
    sync_dns();
    ensure_tablet_mounts();
    ensure_mslg_labels();

    // Ensure runtime dirs exist with app UID ownership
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
                run_cmd(std::string("/system/bin/chcon ") + kMslgLabel + " " + kRdpSock + " 2>/dev/null");
                LOGI("rdp_socket ready after %d ms!", i * 100);
                break;
            }
            usleep(100000);
        }
        // Also relabel any shm files created at startup
        run_cmd(std::string("/system/bin/chcon -R ") + kMslgLabel + " /dev/shm /dev/msl/rdp 2>/dev/null");
    } else {
        LOGW("fork() failed: %s", strerror(errno));
    }
}

static void handle_prop(const std::string &key, const std::string &val) {
    LOGI("CMD: %s = '%s'", key.c_str(), val.c_str());
    set_prop(key, val);

    if (key == "sys.mslg.restart") {
        if (val == "1") {
            start_mslgd();
        } else if (val == "0") {
            stop_mslgd();
        }
    } else if (key == "sys.mslg.mounted") {
        if (val == "1") {
            ensure_tablet_mounts();
            // Do not force-stop if already alive; start if needed
            if (!is_mslgd_alive()) {
                start_mslgd();
            }
        }
    } else if (key == "sys.mslg.setdns" && val == "1") {
        sync_dns();
        set_prop("sys.mslg.setdns", "");
    } else if (key == "sys.mslg.wps.clearuserdata" && val == "1") {
        char cmd[512];
        snprintf(cmd, sizeof(cmd),
                 "rm -rf /data/vendor/rootfs/home/xiaomi/.local/share/Kingsoft /data/vendor/rootfs/home/xiaomi/.config/Kingsoft; "
                 "cp -rf /data/vendor/rootfs/root/.config/Kingsoft /data/vendor/rootfs/home/xiaomi/.config/; "
                 "chmod -R 770 /data/vendor/rootfs/home/xiaomi/.config/Kingsoft; "
                 "chown -R %u:%u /data/vendor/rootfs/home/xiaomi/.config/Kingsoft",
                 g_app_uid, g_app_uid);
        run_cmd(cmd);
        set_prop("sys.mslg.wps.clearuserdata", "");
    } else if (key == "sys.mslg.attached" && !val.empty()) {
        run_cmd("umount /data/vendor/rootfs/docker_storage 2>/dev/null");
        run_cmd("mount --rbind '" + val + "' /data/vendor/rootfs/docker_storage 2>/dev/null");
    } else if (key == "sys.mslg.detached" && val == "1") {
        run_cmd("umount /data/vendor/rootfs/docker_storage 2>/dev/null");
        set_prop("sys.mslg.detached", "0");
    } else if (key == "sys.install.optimg" && val == "kingsoft") {
        set_prop("sys.mslg.optimg.setup", "");
        set_prop("sys.install.optimg", "null");
    }
}

int main(int argc, char **argv) {
    if (argc >= 2) {
        g_app_uid = static_cast<uid_t>(atoi(argv[1]));
    }
    LOGI("muyu_mslgd starting (app_uid=%u)", g_app_uid);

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
    run_cmd(std::string("/system/bin/chcon ") + kMslgLabel + " " + kCtlSock + " 2>/dev/null");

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
        char buf[512];
        ssize_t n = read(cli, buf, sizeof(buf) - 1);
        if (n > 0) {
            buf[n] = '\0';
            while (n > 0 && (buf[n - 1] == '\n' || buf[n - 1] == '\r')) buf[--n] = '\0';
            if (strncmp(buf, "GET ", 4) == 0) {
                std::string val = get_prop(buf + 4);
                std::string reply = "VAL=" + val + "\n";
                (void)write(cli, reply.c_str(), reply.size());
            } else {
                const char *payload = (strncmp(buf, "SET ", 4) == 0) ? (buf + 4) : buf;
                char *eq = const_cast<char *>(strchr(payload, '='));
                if (eq != nullptr) {
                    std::string k(payload, static_cast<size_t>(eq - payload));
                    std::string v(eq + 1);
                    handle_prop(k, v);
                }
                const char *ok = "OK\n";
                (void)write(cli, ok, 3);
            }
        }
        close(cli);
    }
    return 0;
}
