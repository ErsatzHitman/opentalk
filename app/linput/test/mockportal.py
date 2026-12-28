"""A stand-in for xdg-desktop-portal, after its published interfaces: GlobalShortcuts, RemoteDesktop,
Clipboard, and the Registry of host programs. For portal.sh.

    mockportal.py [deny] [noclipboard] [noshortcut] [oldshortcuts] [quiet] [ask] [wtype]

Every call is logged on standard output. The test plays the user through `org.test.User.Do`:
press, release, keys TEXT, allow, close, copy TEXT, copybig FILE, ask MIME, typed.
"""
import os, subprocess, sys, threading
import dbus, dbus.service, dbus.mainloop.glib
from gi.repository import GLib

dbus.mainloop.glib.DBusGMainLoop(set_as_default=True)
bus = dbus.SessionBus()
name = dbus.service.BusName("org.freedesktop.portal.Desktop", bus)
B, AT, how = "org.freedesktop.portal.", "/org/freedesktop/portal/desktop", set(sys.argv[1:])
DENIED = dbus.DBusException("not allowed", name=B + "Error.NotAllowed")


# One write per line: the clipboard is served from another thread.
def log(*words): sys.stdout.write(" ".join(map(str, words)) + "\n"); sys.stdout.flush()
def plain(options): return " ".join(f"{k}={v}" for k, v in sorted(options.items()) if not k.endswith("token") or k == "restore_token")
def table(d): return dbus.Dictionary(d, signature="sv")


class Request(dbus.service.Object):
    @dbus.service.signal(B + "Request", signature="ua{sv}")
    def Response(self, code, results): pass


class Session(dbus.service.Object):
    @dbus.service.signal(B + "Session", signature="a{sv}")
    def Closed(self, details): pass

    @dbus.service.method(B + "Session")
    def Close(self): log("closed"); self.remove_from_connection()


class Remote(dbus.service.Object):
    """Two interfaces have a CreateSession; one Python class holds one method of a name."""
    @dbus.service.method(B + "RemoteDesktop", in_signature="a{sv}", out_signature="o", sender_keyword="who")
    def CreateSession(self, o, who=None):
        self.remote = self.session(who, o)
        self.started = self.wanted = self.shift = False
        return self.answer(who, o, {"session_handle": self.remote})


class Portal(dbus.service.Object):
    keys = remote = None
    token, serial = 0, 0
    clip, offer, waiting, down = {"text/plain;charset=utf-8": b"USER clipboard"}, None, None, set()

    # --- shared
    def answer(self, who, o, results, code=0, then=None, when=20):
        at = f"{AT}/request/{who[1:].replace('.', '_')}/{o['handle_token']}"
        request = Request(bus, at)
        def go():
            request.Response(dbus.UInt32(code), table(results))
            request.remove_from_connection()
            if then: then()
        if when is None: self.waiting = go
        else: GLib.timeout_add(when, lambda: go() and False)
        return dbus.ObjectPath(at)

    def session(self, who, o): return f"{AT}/session/{who[1:].replace('.', '_')}/{o['session_handle_token']}"

    @dbus.service.method("org.freedesktop.DBus.Properties", in_signature="ss", out_signature="v")
    def Get(self, iface, prop):
        known = {"GlobalShortcuts": 1, "RemoteDesktop": 2, "Clipboard": 1}
        if "oldshortcuts" in how: del known["GlobalShortcuts"]
        if iface[len(B):] not in known: raise dbus.DBusException("no such interface", name="org.freedesktop.DBus.Error.InvalidArgs")
        return dbus.UInt32(known[iface[len(B):]])

    @dbus.service.method("org.freedesktop.host.portal.Registry", in_signature="sa{sv}")
    def Register(self, app, o): log("register", app)

    # --- shortcuts
    @dbus.service.method(B + "GlobalShortcuts", in_signature="a{sv}", out_signature="o", sender_keyword="who")
    def CreateSession(self, o, who=None):
        self.keys = self.session(who, o)
        Session(bus, self.keys)
        return self.answer(who, o, {"session_handle": self.keys})

    def shortcuts(self, label): return dbus.Array([dbus.Struct(("dictate", table({"description": "x", "trigger_description": label})), signature="sa{sv}")], signature="(sa{sv})")

    @dbus.service.method(B + "GlobalShortcuts", in_signature="oa(sa{sv})sa{sv}", out_signature="o", sender_keyword="who")
    def BindShortcuts(self, session, wanted, window, o, who=None):
        for i, d in wanted: log("bind", i, plain(d))
        return self.answer(who, o, {"shortcuts": self.shortcuts("" if "noshortcut" in how else "Press Ctrl+Alt+Space")})

    @dbus.service.signal(B + "GlobalShortcuts", signature="osta{sv}")
    def Activated(self, session, i, at, o): pass
    @dbus.service.signal(B + "GlobalShortcuts", signature="osta{sv}")
    def Deactivated(self, session, i, at, o): pass
    @dbus.service.signal(B + "GlobalShortcuts", signature="oa(sa{sv})")
    def ShortcutsChanged(self, session, shortcuts): pass

    # --- keys
    @dbus.service.method(B + "RemoteDesktop", in_signature="oa{sv}", out_signature="o", sender_keyword="who")
    def SelectDevices(self, session, o, who=None):
        log("devices", plain(o))
        return self.answer(who, o, {})

    @dbus.service.method(B + "RemoteDesktop", in_signature="osa{sv}", out_signature="o", sender_keyword="who")
    def Start(self, session, window, o, who=None):
        if "deny" in how: log("start denied"); return self.answer(who, o, {}, code=1)
        self.token += 1
        def then():
            self.started = True
            log("started")
            if self.wanted and "quiet" not in how: self.announce()
        clipboard = self.wanted and "noclipboard" not in how
        results = {"devices": dbus.UInt32(1), "clipboard_enabled": clipboard, "restore_token": f"{os.getpid()}-{self.token}"}
        return self.answer(who, o, results, then=then, when=None if "ask" in how else 20)

    def key(self, code, state):
        if not self.started: raise DENIED
        if state: self.down.add(code)
        else: self.down.discard(code)

    @dbus.service.method(B + "RemoteDesktop", in_signature="oa{sv}iu")
    def NotifyKeyboardKeycode(self, session, o, code, state):
        self.key(int(code), state)
        if code != 110 or not state or 42 not in self.down: return
        log("shift+insert")
        if "wtype" in how: subprocess.Popen(["wtype", "-M", "shift", "-k", "Insert", "-m", "shift"])
        elif self.offer:
            self.serial += 1
            # A busy app takes the text a little later.
            GLib.timeout_add(60, lambda: self.SelectionTransfer(self.remote, "text/plain;charset=utf-8", dbus.UInt32(self.serial)) and False)

    typed = ""
    @dbus.service.method(B + "RemoteDesktop", in_signature="oa{sv}iu")
    def NotifyKeyboardKeysym(self, session, o, sym, state):
        self.key(int(sym), state)
        if state: self.typed += "\t" if sym == 0xFF09 else chr(sym - 0x1000000 if sym > 0x1000000 else sym)

    # --- clipboard
    def announce(self):
        mimes = self.offer if self.offer is not None else list(self.clip)
        self.SelectionOwnerChanged(self.remote, table({"mime_types": dbus.Array(mimes, signature="s"), "session_is_owner": self.offer is not None}))

    @dbus.service.method(B + "Clipboard", in_signature="oa{sv}")
    def RequestClipboard(self, session, o):
        if self.started: raise DENIED
        self.wanted = True

    @dbus.service.method(B + "Clipboard", in_signature="oa{sv}")
    def SetSelection(self, session, o):
        if not self.started: raise DENIED
        self.offer = [str(m) for m in o.get("mime_types", [])]
        log("offered", ",".join(self.offer))
        self.announce()

    @dbus.service.method(B + "Clipboard", in_signature="os", out_signature="h")
    def SelectionRead(self, session, mime):
        if self.offer is not None: raise DENIED
        r, w = os.pipe()
        data = self.clip[str(mime)]
        def send():
            with os.fdopen(w, "wb") as f: f.write(data)
        threading.Thread(target=send, daemon=True).start()
        out = dbus.types.UnixFd(r)
        os.close(r)
        return out

    @dbus.service.method(B + "Clipboard", in_signature="ou", out_signature="h")
    def SelectionWrite(self, session, serial):
        r, w = os.pipe()
        out = dbus.types.UnixFd(w)
        os.close(w)
        def receive():
            with os.fdopen(r, "rb") as f: data = f.read()
            if len(data) > 1000: open(os.environ["RECEIVED"], "wb").write(data); log("received", len(data))
            else: log("received", data.decode())
        threading.Thread(target=receive, daemon=True).start()
        return out

    @dbus.service.method(B + "Clipboard", in_signature="oub")
    def SelectionWriteDone(self, session, serial, ok): log("done", int(ok))
    @dbus.service.signal(B + "Clipboard", signature="osu")
    def SelectionTransfer(self, session, mime, serial): pass
    @dbus.service.signal(B + "Clipboard", signature="oa{sv}")
    def SelectionOwnerChanged(self, session, o): pass

    # --- the user
    @dbus.service.method("org.test.User", in_signature="s", out_signature="s")
    def Do(self, order):
        word, _, rest = str(order).partition(" ")
        if word == "press": self.Activated(self.keys, "dictate", dbus.UInt64(1), {})
        if word == "release": self.Deactivated(self.keys, "dictate", dbus.UInt64(2), {})
        if word == "keys": self.ShortcutsChanged(self.keys, self.shortcuts(rest))
        if word == "allow": self.waiting()
        if word == "close":
            at, self.started, self.offer = self.remote, False, None
            Session(bus, at).Closed({})
        if word == "copy": self.offer, self.clip = None, {"text/plain;charset=utf-8": rest.encode()}; self.announce()
        if word == "copybig": self.offer, self.clip = None, {"application/x-test": open(rest, "rb").read()}; self.announce()
        # An app asks for the clipboard.
        if word == "ask": self.serial += 1; self.SelectionTransfer(self.remote, rest, dbus.UInt32(self.serial))
        if word == "typed": return self.typed
        return ""


class Both(Portal, Remote): pass


Both(bus, AT)
log("ready")
GLib.MainLoop().run()
