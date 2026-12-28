"""Other programs on an X display, for x11.sh. Only libX11, so nothing has to be installed.

    grab KEY       holds a key the way another hotkey program does
    window TITLE   a window that takes no text
    menu           a desktop that opens a menu when Super is pressed and released alone
    group N        switches to the Nth keyboard layout (0 is the first)
    drip           copies something, and hands it over byte by byte without end
    taps KEY N LOG  taps a key N times, waits each time until LOG tells of the release, and prints the
                   longest wait in ms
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


def menu():
    code, lone, e = X.XKeysymToKeycode(d, U(0xFFEB)), False, Event()
    X.XGrabKey(d, code, 1 << 15, root, 0, 1, 1)
    while True:
        X.XNextEvent(d, ctypes.byref(e))
        kind, key = e.raw[0] & 0xFFFFFFFF, e.raw[10] >> 32
        if kind == 2: lone = key == code
        elif kind == 3 and key == code and lone: print("menu", flush=True)


def group(n):
    X.XkbLockGroup(d, 0x100, int(n))
    X.XSync(d, 0)


def drip():
    clipboard, targets, incr, kind_of = atom("CLIPBOARD"), atom("TARGETS"), atom("INCR"), atom("application/x-drip")
    X.XSetSelectionOwner(d, U(clipboard), win, U(0))
    e = Event()
    while True:
        X.XNextEvent(d, ctypes.byref(e))
        kind = e.raw[0] & 0xFFFFFFFF
        if kind == 30:
            _, to, _, target, prop, when = [e.raw[i] for i in (4, 5, 6, 7, 8, 9)]
            X.XSelectInput(d, U(to), L(1 << 22))
            if target == targets: X.XChangeProperty(d, U(to), U(prop), U(4), 32, 0, (U * 1)(kind_of), 1)
            else: X.XChangeProperty(d, U(to), U(prop), U(incr), 32, 0, (U * 1)(1), 1)
            n = Event()
            n.raw[0], n.raw[3], n.raw[4], n.raw[5], n.raw[6], n.raw[7], n.raw[8] = 31, d.value, to, clipboard, target, prop, when
            X.XSendEvent(d, U(to), 0, L(0), ctypes.byref(n))
        elif kind == 28 and e.raw[7] & 0xFFFFFFFF == 1:  # XPropertyEvent: .., window, atom, time, state: the piece was taken
            time.sleep(.3)
            X.XChangeProperty(d, U(e.raw[4]), U(e.raw[5]), U(kind_of), 8, 0, b"x", 1)
        X.XFlush(d)


def taps(key, n, log):
    test, code, worst = ctypes.CDLL("libXtst.so.6"), X.XKeysymToKeycode(d, U(X.XStringToKeysym(key.encode()))), 0
    def ups(): return open(log).read().count("Event.Up")
    for i in range(int(n)):
        before = ups()
        test.XTestFakeKeyEvent(d, code, 1, U(0)); X.XFlush(d)
        time.sleep(i % 40 * 25e-6)
        test.XTestFakeKeyEvent(d, code, 0, U(0)); X.XFlush(d)
        start = time.monotonic()
        while ups() == before and time.monotonic() < start + 2: time.sleep(.002)
        worst = max(worst, time.monotonic() - start)
        time.sleep(.01)
    print(round(worst * 1000))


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


{"grab": grab, "window": window, "menu": menu, "group": group, "drip": drip, "taps": taps, "manager": manager}[sys.argv[1]](*sys.argv[2:])
