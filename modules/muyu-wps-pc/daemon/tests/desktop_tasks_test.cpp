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

    assert(!handle_desktop_state(daemon_socket, "101 -42 3 restore"));
    g_launcher_uid = getuid();
    assert(!handle_desktop_state(daemon_socket, "101 -42 3 restore extra"));
    assert(!handle_desktop_state(daemon_socket, "101 0 3 restore"));
    assert(!handle_desktop_state(daemon_socket, "101 -42 0 max"));
    assert(handle_desktop_state(daemon_socket, "101 -42 3 restore"));
    assert(handle_desktop_state(daemon_socket, "103 -91 3 max"));

    auto *first = find_desktop_window(101);
    auto *second = find_desktop_window(103);
    assert(first && first->session == -42 && !first->maximized);
    assert(second && second->session == -91 && second->maximized);
    assert(handle_desktop_state(daemon_socket, "101 -91 3 off"));
    assert(find_desktop_window(101) == first);
    assert(handle_desktop_state(daemon_socket, "101 -42 3 off"));
    assert(find_desktop_window(101) == nullptr && find_desktop_window(103) == second);
    assert(handle_desktop_state(daemon_socket, "103 -91 3 off"));

    close(sockets[0]);
    close(sockets[1]);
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
    puts("PC Frame task routing tests passed");
}
