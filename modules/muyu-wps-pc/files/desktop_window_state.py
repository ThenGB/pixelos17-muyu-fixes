#!/usr/bin/python3
"""Publish WPS X11 maximize state and per-window titles to the module daemon."""
import ctypes as c
import select
import socket
import time
import urllib.parse

X11 = c.CDLL("libX11.so.6")
Pointer = c.c_void_p
Window = c.c_ulong
Integer = c.c_int
UInt = c.c_uint
X11.XOpenDisplay.argtypes = [c.c_char_p]
X11.XOpenDisplay.restype = Pointer
X11.XFree.argtypes = [Pointer]


class XWindowAttributes(c.Structure):
    _fields_ = [
        ("x", c.c_int), ("y", c.c_int), ("width", c.c_int), ("height", c.c_int),
        ("border_width", c.c_int), ("depth", c.c_int), ("visual", Pointer),
        ("root", Window), ("c_class", c.c_int), ("bit_gravity", c.c_int),
        ("win_gravity", c.c_int), ("backing_store", c.c_int),
        ("backing_planes", Window), ("backing_pixel", Window),
        ("save_under", c.c_int), ("colormap", Window), ("map_installed", c.c_int),
        ("map_state", c.c_int), ("all_event_masks", c.c_long),
        ("your_event_mask", c.c_long), ("do_not_propagate_mask", c.c_long),
        ("override_redirect", c.c_int), ("screen", Pointer),
    ]


class XClientMessageEvent(c.Structure):
    _fields_ = [
        ("type", c.c_int), ("serial", c.c_ulong), ("send_event", c.c_int),
        ("display", Pointer), ("window", Window), ("message_type", Window),
        ("format", c.c_int), ("data", c.c_long * 5),
    ]


def bind(name, result, *args):
    method = getattr(X11, name)
    method.restype = result
    method.argtypes = [Pointer, *args]
    return method


root_window = bind("XDefaultRootWindow", Window)
atom = bind("XInternAtom", Window, c.c_char_p, Integer)
query_tree = bind("XQueryTree", Integer, Window, c.POINTER(Window), c.POINTER(Window),
                  c.POINTER(c.POINTER(Window)), c.POINTER(UInt))
property_value = bind("XGetWindowProperty", Integer, Window, Window, c.c_long, c.c_long,
                      Integer, Window, c.POINTER(Window), c.POINTER(Integer),
                      c.POINTER(Window), c.POINTER(Window), c.POINTER(Pointer))
select_input = bind("XSelectInput", Integer, Window, c.c_long)
connection_number = bind("XConnectionNumber", Integer)
pending = bind("XPending", Integer)
next_event = bind("XNextEvent", Integer, Pointer)
move_resize = bind("XMoveResizeWindow", Integer, Window, Integer, Integer, UInt, UInt)
flush = bind("XFlush", Integer)
get_attributes = bind("XGetWindowAttributes", Integer, Window, c.POINTER(XWindowAttributes))
send_event = bind("XSendEvent", Integer, Window, Integer, c.c_long, Pointer)
SUBSTRUCTURE_NOTIFY = 1 << 19
PROPERTY_CHANGE = 1 << 22
get_geometry = bind("XGetGeometry", Integer, Window, c.POINTER(Window),
                    c.POINTER(Integer), c.POINTER(Integer), c.POINTER(UInt),
                    c.POINTER(UInt), c.POINTER(UInt), c.POINTER(UInt))


def read_property(display, window, key):
    actual, fmt, count, remaining, data = Window(), Integer(), Window(), Window(), Pointer()
    status = property_value(display, window, key, 0, 256, 0, 0,
                            c.byref(actual), c.byref(fmt), c.byref(count),
                            c.byref(remaining), c.byref(data))
    if status != 0 or not data:
        return None
    try:
        if fmt.value == 8:
            return c.string_at(data, count.value)
        if fmt.value == 32:
            return c.cast(data, c.POINTER(Window))[:count.value]
        return None
    finally:
        X11.XFree(data)


def children(display, window):
    root, parent, count, result = Window(), Window(), UInt(), c.POINTER(Window)()
    if not query_tree(display, window, c.byref(root), c.byref(parent),
                      c.byref(result), c.byref(count)):
        return []
    try:
        return result[:count.value]
    finally:
        if result:
            X11.XFree(result)


def geom(display, window):
    root, x, y, w, h, border, depth = Window(), Integer(), Integer(), UInt(), UInt(), UInt(), UInt()
    if get_geometry(display, window, c.byref(root), c.byref(x), c.byref(y),
                    c.byref(w), c.byref(h), c.byref(border), c.byref(depth)):
        return w.value, h.value
    return 0, 0


def is_viewable_top(display, window):
    attrs = XWindowAttributes()
    if not get_attributes(display, window, c.byref(attrs)):
        return False
    return attrs.map_state == 2 and attrs.override_redirect == 0


def is_maximized_flags(flags, keys):
    return (keys["_NET_WM_STATE_MAXIMIZED_HORZ"] in flags
            and keys["_NET_WM_STATE_MAXIMIZED_VERT"] in flags)


_WATCHED_FRAMES = set()
_WATCHED_WINDOWS = set()


def scan_wps_windows(display, root, keys):
    active_prop = read_property(display, root, keys["_NET_ACTIVE_WINDOW"])
    active_win = active_prop[0] if active_prop else 0
    best = 0
    selected = None
    windows = []
    live_frames = set()
    live_windows = set()
    # Weston reparents Xwayland client windows under one frame.
    for frame in children(display, root):
        live_frames.add(frame)
        if frame not in _WATCHED_FRAMES:
            select_input(display, frame, SUBSTRUCTURE_NOTIFY)
            _WATCHED_FRAMES.add(frame)
        for window in [frame, *children(display, frame)]:
            names = read_property(display, window, keys["WM_CLASS"])
            if not isinstance(names, bytes) or b"wpsoffice" not in names.lower().split(b"\0"):
                continue
            types = read_property(display, window, keys["_NET_WM_WINDOW_TYPE"])
            if not types or keys["_NET_WM_WINDOW_TYPE_NORMAL"] not in types:
                continue
            if keys["_NET_WM_WINDOW_TYPE_DIALOG"] in types or keys["_NET_WM_WINDOW_TYPE_SPLASH"] in types:
                continue
            if not is_viewable_top(display, window):
                continue
            if read_property(display, window, keys["WM_TRANSIENT_FOR"]):
                continue
            live_windows.add(window)
            if window not in _WATCHED_WINDOWS:
                select_input(display, window, PROPERTY_CHANGE | SUBSTRUCTURE_NOTIFY)
                _WATCHED_WINDOWS.add(window)
            w, h = geom(display, window)
            if w < 400 or h < 300:
                continue
            raw_title = read_property(display, window, keys["_NET_WM_NAME"])
            if not raw_title:
                raw_title = read_property(display, window, keys["WM_NAME"])
            title = raw_title.decode("utf-8", errors="ignore").strip() if isinstance(raw_title, bytes) else ""
            if not title:
                continue
            is_active = 1 if (window == active_win or frame == active_win) else 0
            flags = read_property(display, window, keys["_NET_WM_STATE"]) or []
            windows.append((window, w, h, is_active, title, flags))
            score = (w * h) + (100_000_000 if is_active else 0)
            if score > best:
                best = score
                selected = (window, flags)
    _WATCHED_FRAMES.intersection_update(live_frames)
    _WATCHED_WINDOWS.intersection_update(live_windows)
    return selected, windows


def publish_prop(key, value):
    try:
        with socket.socket(socket.AF_UNIX) as client:
            client.settimeout(1)
            client.connect("/dev/msl/rdp/.propctl")
            client.sendall(f"SET {key}={value}\n".encode("ascii", errors="ignore"))
            return client.recv(16).startswith(b"OK")
    except OSError:
        return False


def format_titles(windows):
    parts = []
    for xid, w, h, is_active, title, _flags in windows:
        enc = urllib.parse.quote(title[:160], safe="")
        parts.append(f"{xid:x}:{w}x{h}:{is_active}:{enc}")
    return "|".join(parts)[:1900]


def subscribe():
    client = socket.socket(socket.AF_UNIX)
    client.settimeout(0.5)
    try:
        client.connect("/dev/msl/rdp/.propctl")
        client.sendall(b"SUB_MW\n")
        return client
    except OSError:
        client.close()
        return None


def perform_merge_tab(display, root, keys, args_bytes):
    parts = args_bytes.split()
    src_w = src_h = dst_w = dst_h = 0
    if len(parts) >= 4:
        try:
            src_w, src_h, dst_w, dst_h = (int(p) for p in parts[:4])
        except ValueError:
            pass
    _selected, windows = scan_wps_windows(display, root, keys)
    if len(windows) < 2:
        return
    src_xid = 0
    for xid, _w, _h, is_active, _title, _flags in windows:
        if is_active:
            src_xid = xid
            break
    if not src_xid and src_w > 0 and src_h > 0:
        for xid, w, h, _act, _title, _flags in windows:
            if abs(w - src_w) <= 8 and abs(h - src_h) <= 8:
                src_xid = xid
                break
    if not src_xid:
        src_xid = windows[-1][0]
    dst_xid = 0
    for xid, w, h, _act, _title, _flags in windows:
        if xid == src_xid:
            continue
        if dst_w > 0 and dst_h > 0 and abs(w - dst_w) <= 8 and abs(h - dst_h) <= 8:
            dst_xid = xid
            break
    if not dst_xid:
        for xid, _w, _h, _act, _title, _flags in windows:
            if xid != src_xid:
                dst_xid = xid
                break
    if not src_xid or not dst_xid:
        return
    ev = XClientMessageEvent(33, 0, 1, display, src_xid, keys["_MUYU_MERGE_TAB"], 32, (dst_xid, 0, 0, 0, 0))
    send_event(display, src_xid, 0, 0, c.byref(ev))
    flush(display)


def fit_restored_window(display, window, viewport):
    try:
        width, height = (int(part) for part in viewport.split(b"x"))
    except ValueError:
        return
    if 320 <= width <= 8192 and 240 <= height <= 8192:
        # RAIL includes the one-pixel Xwayland border on each side.
        move_resize(display, window, 0, 0, width - 2, height - 2)
        flush(display)


def main():
    display = X11.XOpenDisplay(b":0")
    while not display:
        time.sleep(1)
        display = X11.XOpenDisplay(b":0")

    # A client may close between QueryTree and GetProperty. Ignore stale XIDs.
    error_handler = c.CFUNCTYPE(Integer, Pointer, Pointer)(lambda _display, _event: 0)
    X11.XSetErrorHandler.argtypes = [type(error_handler)]
    X11.XSetErrorHandler(error_handler)
    names = ("WM_CLASS", "_NET_WM_WINDOW_TYPE", "_NET_WM_WINDOW_TYPE_NORMAL",
             "_NET_WM_WINDOW_TYPE_DIALOG", "_NET_WM_WINDOW_TYPE_SPLASH",
             "WM_TRANSIENT_FOR", "_NET_WM_NAME", "WM_NAME", "_NET_ACTIVE_WINDOW",
             "_MUYU_MERGE_TAB", "_NET_WM_STATE",
             "_NET_WM_STATE_MAXIMIZED_HORZ", "_NET_WM_STATE_MAXIMIZED_VERT")
    keys = {name: atom(display, name.encode("ascii"), 0) for name in names}
    root = root_window(display)
    select_input(display, root, SUBSTRUCTURE_NOTIFY | PROPERTY_CHANGE)
    fd = connection_number(display)
    event = (c.c_long * 24)()
    previous = None
    max_win = None
    prev_titles = None
    subscription = None
    viewport = b""
    buffer = b""
    fitted = None
    while True:
        selected, windows = scan_wps_windows(display, root, keys)
        state = "unknown"
        window = None
        if selected is not None:
            window, flags = selected
            state = "maximized" if is_maximized_flags(flags, keys) else "restored"
            if previous == "maximized" and state == "restored":
                if max_win is not None and window != max_win:
                    for wxid, _w, _h, _act, _t, wflags in windows:
                        if wxid == max_win and is_maximized_flags(wflags, keys):
                            window = max_win
                            state = "maximized"
                            break
                elif window == max_win:
                    time.sleep(0.15)
                    recheck = read_property(display, window, keys["_NET_WM_STATE"]) or []
                    if is_maximized_flags(recheck, keys):
                        state = "maximized"
        if state == "maximized":
            max_win = window
        elif state == "unknown":
            max_win = None
        if state != previous and publish_prop("sys.mslg.desktop_state", state):
            previous = state
            if state != "maximized":
                max_win = None
        encoded_titles = format_titles(windows)
        if encoded_titles != prev_titles and publish_prop("sys.mslg.wps_titles", encoded_titles):
            prev_titles = encoded_titles
        if state == "restored" and viewport and selected is not None and window is not None:
            target = (window, viewport)
            if fitted != target:
                fit_restored_window(display, *target)
                fitted = target
        else:
            fitted = None

        if subscription is None:
            subscription = subscribe()
        if pending(display):
            ready = select.select([subscription], [], [], 0)[0] if subscription is not None else []
        else:
            sockets = [fd] if subscription is None else [fd, subscription]
            ready = select.select(sockets, [], [], 8)[0]
        if subscription is not None and subscription in ready:
            try:
                data = subscription.recv(256)
            except OSError:
                data = b""
            if data:
                buffer += data
                if len(buffer) > 4096:
                    buffer = buffer[-1024:]
                *updates, buffer = buffer.split(b"\n")
                for upd in updates:
                    if upd.startswith(b"MERGE_TAB "):
                        perform_merge_tab(display, root, keys, upd[10:])
                    elif upd and b"x" in upd:
                        viewport = upd
            else:
                subscription.close()
                subscription = None
                buffer = b""
        while pending(display):
            next_event(display, c.byref(event))


if __name__ == "__main__":
    main()
