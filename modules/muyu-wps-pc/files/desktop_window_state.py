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
raise_window = bind("XRaiseWindow", Integer, Window)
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


def scan_wps_windows(display, root, keys):
    active_prop = read_property(display, root, keys["_NET_ACTIVE_WINDOW"])
    active_win = active_prop[0] if active_prop else 0
    best = 0
    selected = None
    windows = []
    # Weston reparents Xwayland client windows under one frame.
    for frame in children(display, root):
        select_input(display, frame, SUBSTRUCTURE_NOTIFY)
        for window in [frame, *children(display, frame)]:
            names = read_property(display, window, keys["WM_CLASS"])
            if not isinstance(names, bytes) or b"wpsoffice" not in names.lower().split(b"\0"):
                continue
            types = read_property(display, window, keys["_NET_WM_WINDOW_TYPE"])
            if not types or keys["_NET_WM_WINDOW_TYPE_NORMAL"] not in types:
                continue
            if keys["_NET_WM_WINDOW_TYPE_DIALOG"] in types or keys["_NET_WM_WINDOW_TYPE_SPLASH"] in types:
                continue
            select_input(display, window, PROPERTY_CHANGE | SUBSTRUCTURE_NOTIFY)
            w, h = geom(display, window)
            size = w * h
            if w >= 400 and h >= 300:
                raw_title = read_property(display, window, keys["_NET_WM_NAME"])
                if not raw_title:
                    raw_title = read_property(display, window, keys["WM_NAME"])
                title = raw_title.decode("utf-8", errors="ignore").strip() if isinstance(raw_title, bytes) else ""
                if title:
                    is_active = 1 if (window == active_win or frame == active_win) else 0
                    windows.append((window, w, h, is_active, title))
            is_active_win = (window == active_win or frame == active_win)
            score = size + (100_000_000 if is_active_win else 0)
            if score > best:
                best = score
                flags = read_property(display, window, keys["_NET_WM_STATE"]) or []
                selected = (window, flags)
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
    for xid, w, h, is_active, title in windows:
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


_XTST = None


def _find_merge_frames(display):
    root = root_window(display)
    src_frame = None
    dst_frame = None
    src_y = 0
    for frame in children(display, root):
        r, x, y, w, h, border, depth = Window(), Integer(), Integer(), UInt(), UInt(), UInt(), UInt()
        if not get_geometry(display, frame, c.byref(r), c.byref(x), c.byref(y),
                            c.byref(w), c.byref(h), c.byref(border), c.byref(depth)):
            continue
        if w.value < 320 or h.value < 240:
            continue
        if y.value >= 120:
            src_frame = frame
            src_y = y.value
        elif y.value <= 40:
            dst_frame = frame
    return src_frame, src_y, dst_frame


def perform_merge_tab(display, args_bytes):
    global _XTST
    parts = args_bytes.split()
    try:
        if len(parts) >= 5:
            sx, sy_local, dx, dy, y_off = (int(p) for p in parts[:5])
        else:
            sx, sy_abs, dx, dy = (int(p) for p in parts[:4])
            y_off = 240
            sy_local = max(36, sy_abs - y_off)
    except ValueError:
        return
    try:
        if _XTST is None:
            _XTST = c.CDLL("libXtst.so.6")
            _XTST.XTestFakeMotionEvent.argtypes = [Pointer, Integer, Integer, Integer, c.c_ulong]
            _XTST.XTestFakeButtonEvent.argtypes = [Pointer, UInt, Integer, c.c_ulong]
    except OSError:
        return
    # Ensure any stuck X11 mouse button 1 from the Android touch gesture is released first
    _XTST.XTestFakeButtonEvent(display, 1, 0, 0)
    flush(display)

    # Poll up to 600ms for Weston RAIL SNAP to actually shift the source frame down
    src_frame, actual_y, dst_frame = None, y_off, None
    for _ in range(24):
        src_frame, found_y, dst_frame = _find_merge_frames(display)
        if src_frame is not None and dst_frame is not None:
            actual_y = found_y
            break
        time.sleep(0.025)

    # Stack dst below src so dst's tab bar (y=0..90) is 100% unobstructed while src sits at y=actual_y
    if dst_frame is not None:
        raise_window(display, dst_frame)
    if src_frame is not None:
        raise_window(display, src_frame)
    flush(display)
    time.sleep(0.08)

    start_y = actual_y + sy_local
    _XTST.XTestFakeMotionEvent(display, -1, sx, start_y, 0)
    flush(display)
    time.sleep(0.06)
    _XTST.XTestFakeButtonEvent(display, 1, 1, 0)
    flush(display)
    time.sleep(0.14)
    steps = 24
    for i in range(1, steps + 1):
        nx = sx + (dx - sx) * i // steps
        ny = start_y + (dy - start_y) * i // steps
        _XTST.XTestFakeMotionEvent(display, -1, nx, ny, 0)
        flush(display)
        time.sleep(0.016)
    time.sleep(0.22)
    _XTST.XTestFakeButtonEvent(display, 1, 0, 0)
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
             "_NET_WM_NAME", "WM_NAME", "_NET_ACTIVE_WINDOW",
             "_NET_WM_STATE", "_NET_WM_STATE_MAXIMIZED_HORZ", "_NET_WM_STATE_MAXIMIZED_VERT")
    keys = {name: atom(display, name.encode("ascii"), 0) for name in names}
    root = root_window(display)
    select_input(display, root, SUBSTRUCTURE_NOTIFY | PROPERTY_CHANGE)
    fd = connection_number(display)
    event = (c.c_long * 24)()
    previous = None
    prev_titles = None
    subscription = None
    viewport = b""
    buffer = b""
    fitted = None
    while True:
        selected, windows = scan_wps_windows(display, root, keys)
        state = "unknown"
        if selected is not None:
            window, flags = selected
            state = "maximized" if all(keys[name] in flags for name in names[-2:]) else "restored"
        if state != previous and publish_prop("sys.mslg.desktop_state", state):
            previous = state
        encoded_titles = format_titles(windows)
        if encoded_titles != prev_titles and publish_prop("sys.mslg.wps_titles", encoded_titles):
            prev_titles = encoded_titles
        if state == "restored" and viewport and selected is not None:
            target = (window, viewport)
            if fitted != target:
                fit_restored_window(display, *target)
                fitted = target
        else:
            fitted = None

        if subscription is None:
            subscription = subscribe()
        sockets = [fd] if subscription is None else [fd, subscription]
        ready = [] if pending(display) else select.select(sockets, [], [], 2)[0]
        if subscription is not None and subscription in ready:
            try:
                data = subscription.recv(256)
            except OSError:
                data = b""
            if data:
                buffer += data
                *updates, buffer = buffer.split(b"\n")
                for upd in updates:
                    if upd.startswith(b"MERGE_TAB "):
                        perform_merge_tab(display, upd[10:])
                    elif upd:
                        viewport = upd
            else:
                subscription.close()
                subscription = None
                buffer = b""
        while pending(display):
            next_event(display, c.byref(event))


if __name__ == "__main__":
    main()
