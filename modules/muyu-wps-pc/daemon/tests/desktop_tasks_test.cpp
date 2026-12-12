#include <assert.h>

#define main daemon_main
#include "../muyu_mslgd.cpp"
#undef main

static constexpr const char *kWorkspace =
        "com.xiaomi.wpslauncher/com.xiaomi.mslglibrary.presentation.LinuxVirtualActivity";

static int choose(bool second_visible, int target, Bounds *bounds) {
    FILE *tasks = tmpfile();
    assert(tasks);
    fprintf(tasks, "RootTask id=100 bounds=[0,0][3200,2136] displayId=0 userId=0\n"
                   " configuration={mWindowingMode=freeform}\n"
                   "  taskId=101: %s bounds=[310,210][2710,1710] userId=0 visible=true\n"
                   "  taskId=103: %s bounds=[450,280][2750,1680] userId=0 visible=%s\n"
                   "  taskId=104: com.android.settings/.Settings bounds=[80,80][1200,900] visible=true\n"
                   "RootTask id=200 bounds=[0,0][1600,1200] displayId=2 userId=0\n"
                   " configuration={mWindowingMode=freeform}\n"
                   "  taskId=201: %s bounds=[20,20][1300,950] userId=0 visible=true\n"
                   "RootTask id=300 bounds=[0,0][3200,2136] displayId=0 userId=0\n"
                   " configuration={mWindowingMode=fullscreen}\n"
                   "  taskId=301: %s bounds=[0,0][3200,2136] userId=0 visible=true\n",
            kWorkspace, kWorkspace, second_visible ? "true" : "false", kWorkspace, kWorkspace);
    rewind(tasks);
    Bounds desk = {};
    int chosen = select_wps_desktop_task(tasks, target, bounds, &desk);
    if (chosen > 0) assert(desk.width() == 3200 && desk.height() == 2136);
    fclose(tasks);
    return chosen;
}

static void check_registrations() {
    int sockets[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM, 0, sockets) == 0);
    int daemon_socket = sockets[0];

    assert(strcmp(handle_desktop_state(daemon_socket, "101 -42 3 restore"), "ERR\n") == 0);
    g_launcher_uid = getuid();
    assert(strcmp(handle_desktop_state(daemon_socket, "101 -42 3 restore extra"), "ERR\n") == 0);
    assert(strcmp(handle_desktop_state(daemon_socket, "101 0 3 restore"), "ERR\n") == 0);
    assert(strcmp(handle_desktop_state(daemon_socket, "101 -42 0 max"), "ERR\n") == 0);
    assert(strcmp(handle_desktop_state(daemon_socket, "101 -42 3 restore"), "OK\n") == 0);
    assert(strcmp(handle_desktop_state(daemon_socket, "103 -91 3 max"), "OK\n") == 0);

    auto *first = find_desktop_window(101);
    auto *second = find_desktop_window(103);
    assert(first && first->session == -42 && !first->maximized);
    assert(second && second->session == -91 && second->maximized);
    assert(strcmp(handle_desktop_state(daemon_socket, "101 -91 3 off"), "OK\n") == 0);
    assert(find_desktop_window(101) == first);
    assert(strcmp(handle_desktop_state(daemon_socket, "101 -42 3 off"), "OK\n") == 0);
    assert(find_desktop_window(101) == nullptr && find_desktop_window(103) == second);
    assert(strcmp(handle_desktop_state(daemon_socket, "103 -91 3 off"), "OK\n") == 0);

    close(sockets[0]);
    close(sockets[1]);
}

static void check_viewport_routing() {
    int launcher[2], rdp[2], legacy[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM, 0, launcher) == 0);
    assert(socketpair(AF_UNIX, SOCK_STREAM, 0, rdp) == 0);
    assert(socketpair(AF_UNIX, SOCK_STREAM, 0, legacy) == 0);
    add_mw_subscriber(rdp[0], getpid());
    add_mw_subscriber(legacy[0], 0);
    assert(!handle_rail_session(rdp[0], "-42"));
    g_rdp_uid = getuid();
    assert(handle_rail_session(rdp[0], "-42"));
    assert(!store_workarea("SNAP -42 3 1200 840"));
    assert(strcmp(handle_desktop_state(launcher[0], "101 -42 3 restore 1200 840 1 1200 944"), "SNAP\n") == 0);
    assert(strcmp(handle_desktop_state(launcher[0], "103 -91 3 restore 1280 880 1 1280 984"), "OK\n") == 0);
    assert(strcmp(handle_desktop_state(launcher[0], "104 -42 4 restore 310 840 1 310 944"), "ERR\n") == 0);
    assert(strcmp(handle_desktop_state(launcher[0], "101 -42 3 restore 1200 840 0 1200 944"), "SNAP\n") == 0);
    assert(store_workarea("1280x880"));
    char buffer[128] = {};
    ssize_t len = recv(rdp[1], buffer, sizeof(buffer) - 1, MSG_DONTWAIT);
    assert(len > 0 && strcmp(buffer, "0x0\nSNAP -42 3 1200 840\n") == 0);
    memset(buffer, 0, sizeof(buffer));
    len = recv(legacy[1], buffer, sizeof(buffer) - 1, MSG_DONTWAIT);
    assert(len > 0 && strcmp(buffer, "0x0\n") == 0);

    auto *entry = find_desktop_window(101);
    assert(entry);
    entry->has_requested_resize = true;
    entry->requested_maximized = true;
    g_desktop_area_width = 1200;
    g_desktop_area_height = 840;
    assert(route_viewport(*entry, true));
    assert(recv(rdp[1], buffer, sizeof(buffer), MSG_DONTWAIT) == -1 && errno == EAGAIN);

    entry->requested_maximized = false;
    assert(route_viewport(*entry, true));
    memset(buffer, 0, sizeof(buffer));
    len = recv(rdp[1], buffer, sizeof(buffer) - 1, MSG_DONTWAIT);
    assert(len > 0 && strcmp(buffer, "SNAP -42 3 1200 840\n") == 0);


    assert(strcmp(handle_desktop_state(launcher[0], "101 -42 3 restore 1200 840 1 1200 944 320 180"), "SNAP\n") == 0);
    memset(buffer, 0, sizeof(buffer));
    len = recv(rdp[1], buffer, sizeof(buffer) - 1, MSG_DONTWAIT);
    assert(len > 0 && strcmp(buffer, "SNAP -42 3 320 180 1200 840\n") == 0);
    assert(strcmp(handle_desktop_move(launcher[0], "101 0 0"), "OK\n") == 0);
    assert(strcmp(handle_desktop_move(launcher[0], "0 10 10"), "ERR\n") == 0);

    assert(strcmp(handle_desktop_state(launcher[0], "101 -42 3 off"), "OK\n") == 0);
    memset(buffer, 0, sizeof(buffer));
    len = recv(legacy[1], buffer, sizeof(buffer) - 1, MSG_DONTWAIT);
    assert(len > 0 && strcmp(buffer, "1280x880\n") == 0);
    assert(strcmp(handle_desktop_state(launcher[0], "103 -91 3 off"), "OK\n") == 0);
    close(launcher[0]);
    close(launcher[1]);
    close(rdp[0]);
    close(rdp[1]);
    close(legacy[0]);
    close(legacy[1]);
}

int main() {
    Bounds bounds = {};
    assert(choose(true, 0, &bounds) == -1); // Legacy events have no task ID.
    assert(choose(false, 0, &bounds) == 101);
    assert(choose(true, 101, &bounds) == 101 && bounds.left == 310 && bounds.top == 210);
    assert(choose(true, 103, &bounds) == 103 && bounds.left == 450 && bounds.top == 280);
    assert(choose(false, 103, &bounds) == -1);
    assert(choose(true, 104, &bounds) == -1);
    assert(choose(true, 201, &bounds) == -1);
    assert(choose(true, 301, &bounds) == -1);
    check_registrations();
    check_viewport_routing();
    puts("PC Frame task routing tests passed");
}
