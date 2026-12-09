#!/usr/bin/python3
"""Publish the main WPS window's standard X11 maximize state to the module daemon."""
import ctypes as c
import select
import socket
import time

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
SUBSTRUCTURE_NOTIFY = 1 << 19
PROPERTY_CHANGE = 1 << 22
get_geometry = bind("XGetGeometry", Integer, Window, c.POINTER(Window),
                    c.POINTER(Integer), c.POINTER(Integer), c.POINTER(UInt),
                    c.POINTER(UInt), c.POINTER(UInt), c.POINTER(UInt))


def read_property(display, window, key):
    actual, fmt, count, remaining, data = Window(), Integer(), Window(), Window(), Pointer()
    status = property_value(display, window, key, 0, 64, 0, 0,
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


def area(display, window):
    root, x, y, w, h, border, depth = Window(), Integer(), Integer(), UInt(), UInt(), UInt(), UInt()
    if get_geometry(display, window, c.byref(root), c.byref(x), c.byref(y),
                    c.byref(w), c.byref(h), c.byref(border), c.byref(depth)):
        return w.value * h.value
    return 0


def main_window(display, root, keys):
    best = 0
    state = None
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
            select_input(display, window, PROPERTY_CHANGE | SUBSTRUCTURE_NOTIFY)
            size = area(display, window)
            if size > best:
                best = size
                state = read_property(display, window, keys["_NET_WM_STATE"]) or []
    return state


def publish(state):
    try:
        with socket.socket(socket.AF_UNIX) as client:
            client.settimeout(1)
            client.connect("/dev/msl/rdp/.propctl")
            client.sendall(f"SET sys.mslg.desktop_state={state}\n".encode("ascii"))
            return client.recv(16).startswith(b"OK")
    except OSError:
        return False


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
             "_NET_WM_STATE", "_NET_WM_STATE_MAXIMIZED_HORZ", "_NET_WM_STATE_MAXIMIZED_VERT")
    keys = {name: atom(display, name.encode("ascii"), 0) for name in names}
    root = root_window(display)
    select_input(display, root, SUBSTRUCTURE_NOTIFY)
    fd = connection_number(display)
    event = (c.c_long * 24)()
    previous = None
    while True:
        flags = main_window(display, root, keys)
        state = "unknown"
        if flags is not None:
            state = "maximized" if all(keys[name] in flags for name in names[-2:]) else "restored"
        if state != previous and publish(state):
            previous = state
        # Keep a slow retry for frames that are recreated or a restarting daemon.
        if not pending(display):
            select.select([fd], [], [], 2)
        while pending(display):
            next_event(display, c.byref(event))


if __name__ == "__main__":
    main()
