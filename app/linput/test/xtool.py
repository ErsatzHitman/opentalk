"""Other programs on an X display, for x11.sh. Only libX11, so nothing has to be installed.

    grab KEY       holds a key the way another hotkey program does
    window TITLE   a window that takes no text
    manager        a clipboard manager: keeps the clipboard of a program that ends (freedesktop.org's
                   clipboard-manager protocol)
"""
import ctypes, sys, time

X = ctypes.CDLL("libX11.so.6")
L, U = ctypes.c_long, ctypes.c_ulong
X.XOpenDisplay.restype = ctypes.c_void_p
for name in ("XDefaultRootWindow", "XCreateSimpleWindow", "XInternAtom", "XGetSelectionOwner", "XStringToKeysym"):
    getattr(X, name).restype = U


class Event(ctypes.Structure):
    _fields_ = [("raw", L * 24)]


d = ctypes.c_void_p(X.XOpenDisplay(None))
root = U(X.XDefaultRootWindow(d))
win = U(X.XCreateSimpleWindow(d, root, 100, 100, 200, 100, 0, U(0), U(0)))


def atom(name): return X.XInternAtom(d, name.encode(), 0)


def grab(key):
    code = X.XKeysymToKeycode(d, U(X.XStringToKeysym(key.encode())))
    X.XGrabKey(d, code, 0, root, 0, 1, 1)
    X.XSync(d, 0)
    while True: time.sleep(1)


def window(title):
    X.XStoreName(d, win, title.encode())
    X.XMapWindow(d, win)
    e = Event()
    while True: X.XNextEvent(d, ctypes.byref(e))


def take(prop):
    """(type, bytes) of a property of our window; it is deleted."""
    ty, fmt, n, left, data = U(), ctypes.c_int(), U(), U(), ctypes.c_void_p()
    X.XGetWindowProperty(d, win, U(prop), L(0), L(1 << 24), 1, U(0), ctypes.byref(ty), ctypes.byref(fmt), ctypes.byref(n), ctypes.byref(left), ctypes.byref(data))
    size = n.value * {8: 1, 16: 2, 32: 8}.get(fmt.value, 0)
    return ctypes.string_at(data, size) if size else b""


def manager():
    clipboard, me, text, targets, slot = atom("CLIPBOARD"), atom("CLIPBOARD_MANAGER"), atom("UTF8_STRING"), atom("TARGETS"), atom("SLOT")
    X.XSetSelectionOwner(d, U(me), win, U(0))
    kept, asked, e = b"", None, Event()

    def answer(done):
        # XSelectionEvent: type, serial, send_event, display, requestor, selection, target, property, time
        n = Event()
        n.raw[0], n.raw[3], n.raw[4], n.raw[5], n.raw[6], n.raw[7], n.raw[8] = 31, d.value, asked[0], asked[1], asked[2], asked[3] if done else 0, asked[4]
        X.XSendEvent(d, U(asked[0]), 0, L(0), ctypes.byref(n))
        X.XFlush(d)

    while True:
        if kept and not X.XPending(d):
            # The program that had the clipboard is gone.
            if X.XGetSelectionOwner(d, U(clipboard)) == 0: X.XSetSelectionOwner(d, U(clipboard), win, U(0)); X.XFlush(d)
            time.sleep(.05)
            continue
        X.XNextEvent(d, ctypes.byref(e))
        kind = e.raw[0] & 0xFFFFFFFF
        if kind == 30:  # XSelectionRequestEvent: .., owner, requestor, selection, target, property, time
            asked = list(e.raw[5:10])
            if asked[1] == me: X.XConvertSelection(d, U(clipboard), U(text), U(slot), win, U(0)); X.XFlush(d)
            elif asked[2] == targets:
                X.XChangeProperty(d, U(asked[0]), U(asked[3]), U(4), 32, 0, (U * 1)(text), 1)
                answer(True)
            else:
                X.XChangeProperty(d, U(asked[0]), U(asked[3]), U(text), 8, 0, kept, len(kept))
                answer(asked[2] == text)
        elif kind == 31:  # what we asked for has come
            kept = take(slot)
            answer(True)


{"grab": grab, "window": window, "manager": manager}[sys.argv[1]](*sys.argv[2:])
