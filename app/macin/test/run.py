"""Runs macin.main on Linux against fake_mac.c, a small Mac, and checks what the layers do.

    python3 app/macin/test/run.py [-k TEXT] [-v] [--keep DIR]

The sources are copied to a temporary folder, where `@target(os: "macos")` becomes "linux"; nothing else is
changed but the way Objective-C is called. So the threads, the run loops, the event tap, the promises and
every limit really run. What only a Mac can show is what macOS itself does. Needs x86-64, clang and `blood`; about a minute.
"""
import argparse, os, pathlib, re, shutil, subprocess, sys, tempfile, threading, time

here = pathlib.Path(__file__).resolve().parent
app = here.parents[1]
args = argparse.ArgumentParser()
args.add_argument("-k", default=""); args.add_argument("-v", action="store_true"); args.add_argument("--keep")
args = args.parse_args()

US = {"shift": 0x20002, "ctrl": 0x40001, "alt": 0x80020, "ralt": 0x80040, "cmd": 0x100008, "fn": 0x800000}
KEY = {"space": 0x31, "esc": 0x35, "q": 0x0C, "a": 0x00, "f13": 0x69, "globe": 0xB3}
MODIFIER = {"shift": 0x38, "ctrl": 0x3B, "alt": 0x3A, "ralt": 0x3D, "cmd": 0x37, "fn": 0x3F}
SETUP = """app 501 com.apple.TextEdit /Applications/TextEdit.app
app 502 com.apple.mail /Applications/Mail.app
app 503 com.apple.dock /System/Dock.app
app 504 com.microsoft.rdc.macos /Applications/Remote.app
app 505 com.apple.Terminal /Applications/Terminal.app
set 501 role AXTextArea
front 501
copy public.utf8-plain-text=user;public.html=<b>user</b>|public.file-url=file:///a
"""


def build(folder):
    for f in app.rglob("*"):
        if f.suffix not in (".blood", ".lock") or "vendor" in f.parts: continue
        to = folder / f.relative_to(app)
        to.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy(f, to)
    macin = folder / "macin"
    shutil.copy(here / "fake_mac.c", macin)
    for f in macin.glob("*.blood"):
        s = f.read_text("utf-8").replace('@target(os: "macos")', '@target(os: "linux")').replace("std.os.target() is .MacOs", "std.os.target() is .Linux")
        s = s.replace("macos: Link {", 'linux: Link { c_sources: ["fake_mac.c"] }\n        macos: Link {').replace("symbols: [", 'symbols: ["fake_*", ')
        if f.name == "sys.blood":
            # Blood has no Objective-C for Linux: classes and methods become C functions of fake_mac.c. The C
            # functions get names of their own too, except the few that Linux has as well.
            names = set(re.findall(r'= "(\w+)"|@c_symbol\("(?!otk_)(\w+)"\)', s))
            names = sorted({a or b for a, b in names} - {"getpid", "usleep", "memcpy"})
            methods = " ".join(f'METHOD({name}, "{sel}")' for sel, name in re.findall(r'@objc\("([^"]+)"\) fn (\w+)\(', s))
            (macin / "names.h").write_text("".join(f"#define {n} fake_{n}\n" for n in names) + f"#define METHODS_OF_OS {methods}\n")
            for n in names: s = s.replace(f'"{n}"', f'"fake_{n}"')
            s = re.sub(r'@objc_class\("(\w+)"\) (.*)', r'\2 = "fake_class_\1"', s)
            s = re.sub(r'@objc\("[^"]+"\) (fn (\w+)\(.*)', r'\1 = "fake_method_\2"', s)
        f.write_text(s, "utf-8")
    env = dict(os.environ, PATH=f"{pathlib.Path.home()}/.blood/bin:{os.environ['PATH']}")
    program = folder / "macin-on-fake"
    run = subprocess.run(["blood", "build", "macin.main.main", "--dev", "--symbols", "-o", program], cwd=folder, env=env, capture_output=True, text=True)
    if run.returncode or not program.exists(): sys.exit(f"build failed\n{run.stdout[-3000:]}{run.stderr[-6000:]}")
    return program


class Failed(Exception): pass


class Mac:
    """The program and the Mac around it."""
    def __init__(self, folder, more=""):
        self.folder = pathlib.Path(tempfile.mkdtemp(dir=folder))
        os.mkfifo(self.folder / "orders")
        (self.folder / "setup").write_text(SETUP + more, "utf-8")
        env = dict(os.environ, FAKE_MAC=str(self.folder / "orders"), FAKE_MAC_SETUP=str(self.folder / "setup"))
        self.p = subprocess.Popen([program], env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace")
        self.lines, self.at, self.new, self.syncs = [], 0, threading.Condition(), 0
        threading.Thread(target=self.read, daemon=True).start()
        # Also for reading, so that this does not wait for a program that is gone.
        self.orders = os.fdopen(os.open(self.folder / "orders", os.O_RDWR), "w", encoding="utf-8")

    def read(self):
        for line in self.p.stdout:
            with self.new: self.lines.append((time.monotonic(), line.rstrip("\n"))); self.new.notify_all()
            if args.v: print("     ", line.rstrip("\n"))

    def do(self, line): self.p.stdin.write(line + "\n"); self.p.stdin.flush()
    def mac(self, line): self.orders.write(line + "\n"); self.orders.flush()

    def wait(self, pattern, seconds=5):
        """The time of the next line that matches; what lies before it is over."""
        end = time.monotonic() + seconds
        with self.new:
            while True:
                for i in range(self.at, len(self.lines)):
                    if re.search(pattern, self.lines[i][1]): self.at = i + 1; self.line = self.lines[i][1]; return self.lines[i][0]
                left = end - time.monotonic()
                if left <= 0: raise Failed(f"no {pattern!r} within {seconds} s; since then:\n" + "\n".join("        " + l for _, l in self.lines[self.at:]))
                self.new.wait(left)

    def both(self, *patterns):
        """Two threads say them, in any order. The time of the first pattern."""
        at = self.at; ends = []; times = []
        for p in patterns: self.at = at; times.append(self.wait(p)); ends.append(self.at)
        self.at = max(ends)
        return times[0]

    def none(self, pattern, seconds=0.3):
        time.sleep(seconds)
        with self.new:
            for _, l in self.lines[self.at:]:
                if re.search(pattern, l): raise Failed(f"unexpected: {l}")

    def sync(self):
        self.syncs += 1
        self.mac(f"sync {self.syncs}")
        self.wait(f"^mac sync {self.syncs}$")

    def press(self, *names):
        """The modifiers one after the other, then the last key; `up` lets go."""
        flags = 0
        for n in names:
            if n in MODIFIER: flags |= US[n]; self.mac(f"flags {MODIFIER[n]} {flags}")
            else: self.mac(f"down {KEY[n]} {flags}")
    def up(self, *names):
        flags = 0
        for n in names: flags |= US.get(n, 0)
        for n in reversed(names):
            if n in MODIFIER: flags &= ~US[n]; self.mac(f"flags {MODIFIER[n]} {flags}")
            else: self.mac(f"up {KEY[n]} {flags}")

    def alive(self):
        self.mac("count"); self.wait("^mac alive")
        return {k: int(v) for k, v in re.findall(r"(\w+)=(-?\d+)", self.line)}

    def end(self):
        if self.p.poll() is None:
            self.do("quit")
            try: self.p.wait(8)
            except subprocess.TimeoutExpired: self.p.kill(); raise Failed("the program does not end")
        time.sleep(0.05)
        for pipe in (self.orders, self.p.stdin):
            try: pipe.close()
            except BrokenPipeError: pass
        if self.p.returncode: raise Failed(f"ended with {self.p.returncode}: " + "\n".join(l for _, l in self.lines[-5:]))
        broken = [l for _, l in self.lines if l.startswith("mac ERROR")]
        if broken: raise Failed("\n        ".join(broken[:5]))


CASES = []
def case(name, more=""):
    def add(f): CASES.append((name, more, f)); return f
    return add


# --- the hotkey

@case("the hotkey works and is kept from the app; other keys pass")
def _(m):
    m.do("start Alt+Space"); m.wait("^live")
    m.press("alt", "space"); m.wait("^key Event.Down"); m.up("alt", "space"); m.wait("^key Event.Up")
    m.none("gets key 49")
    m.press("a"); m.wait("app 501 gets key 0 down")

@case("without the permission it says so, and is live as soon as it is given", "allow 0")
def _(m):
    m.do("start Alt+Space"); m.wait("^lost macOS has not allowed OpenTalk to control this Mac$")
    m.none("^(lost|live)", 2.5)
    m.mac("allow 1"); m.wait("^live", 2.5)
    m.press("alt", "space"); m.wait("^key Event.Down")

@case("a permission that is taken away frees the keyboard at once, and a held press ends")
def _(m):
    m.do("start Alt+Space"); m.wait("^live")
    m.press("alt", "space"); m.wait("^key Event.Down")
    m.mac("tapok 0"); m.mac("allow 0"); m.mac("news")
    a = m.wait("^mac tap off"); m.wait("^key Event.Up"); m.wait("^lost")
    m.press("a"); m.wait("app 501 gets key 0 down")
    m.mac("tapok 1"); m.mac("allow 1"); m.mac("news"); m.wait("^live", 1)

@case("a tap that macOS switched off is on again with the next key")
def _(m):
    m.do("start Alt+Space"); m.wait("^live")
    m.mac("tapoff"); m.mac("news"); m.wait("^warning .*switched the keyboard tap off; it is on again", 2)
    m.press("alt", "space"); m.wait("^key Event.Down")

@case("after sleep the tap is made anew")
def _(m):
    m.do("start Alt+Space"); m.wait("^live")
    m.mac("tapdead"); m.sync(); m.do("reset"); m.wait("^mac tap made", 2)
    m.press("alt", "space"); m.wait("^key Event.Down")
    m.none("^(lost|live)")

@case("a wake without the permission says so, and one during a press ends it")
def _(m):
    m.do("start Alt+Space"); m.wait("^live"); m.press("alt", "space"); m.wait("^key Event.Down"); m.do("reset"); m.both("^key Event.Up", "^mac tap made")
    m.up("alt", "space"); m.mac("allow 0"); m.mac("tapok 0"); m.sync(); m.do("reset"); m.wait("^lost macOS has not allowed", 1); m.none("^live")

@case("a hotkey that is a right modifier is held while other keys go by")
def _(m):
    m.do("start RightAlt"); m.wait("^live")
    m.press("ralt"); m.wait("^key Event.Down"); time.sleep(1.1)
    m.mac(f"down 0 {US['ralt']}"); m.mac(f"up 0 {US['ralt']}"); m.none("^key")
    m.up("ralt"); m.wait("^key Event.Up")

@case("fn, and its globe action")
def _(m):
    m.do("start Fn"); m.wait("^live")
    m.press("fn"); m.wait("^key Event.Down"); m.mac(f"down {KEY['globe']} {US['fn']}"); m.mac(f"up {KEY['globe']} {US['fn']}")
    m.up("fn"); m.wait("^key Event.Up"); m.none("gets key 179")

@case("a shortcut that begins with the hotkey interrupts it")
def _(m):
    m.do("start Control+Super"); m.wait("^live")
    m.press("ctrl", "cmd", "q"); m.wait("^key Event.Down"); m.both("^key Event.Interrupted", "app 501 gets key 12 down")

@case("esc is ours only while it is wanted, and secure input is explained once")
def _(m):
    m.do("start Alt+Space"); m.wait("^live")
    m.press("esc"); m.wait("app 501 gets key 53 down"); m.up("esc")
    m.mac("secure 505"); m.sync(); m.do("esc on")
    m.wait("^warning macin secure keyboard entry is on in Terminal: macOS hides Esc from us, so it cannot cancel this dictation$")
    m.press("esc"); m.wait("^key Event.Escape"); m.up("esc"); m.none("gets key 53")
    m.do("esc on"); m.none("^warning")
    m.do("esc off"); m.do("esc on"); m.wait("^warning macin secure")

@case("a hotkey is recorded")
def _(m):
    m.do("start Alt+Space"); m.wait("^live"); m.do("capture"); time.sleep(0.1)
    m.press("ctrl", "f13"); m.wait("^capturing Control$"); m.wait("^capturing Control.F13$"); m.up("ctrl", "f13"); m.wait("^captured Control.F13$")
    m.none("gets key"); m.do("endcapture"); time.sleep(0.1)
    m.do("capture"); time.sleep(0.1); m.press("esc"); m.wait("^capture cancelled")

@case("the letter of the hotkey follows the layout", "layout dvorak")
def _(m):
    m.do("start Alt+V"); m.wait("^live"); time.sleep(0.1)
    m.mac(f"flags 58 {US['alt']}"); m.mac(f"down 9 {US['alt']}"); m.none("^key"); m.mac(f"down 47 {US['alt']}"); m.wait("^key Event.Down")

@case("a new layout moves the hotkey with its letter")
def _(m):
    m.do("start Alt+V"); m.wait("^live"); time.sleep(0.1); m.mac("layout dvorak"); m.sync(); m.do("reset"); time.sleep(0.3)
    m.mac(f"flags 58 {US['alt']}"); m.mac(f"down 9 {US['alt']}"); m.none("^key"); m.mac(f"down 47 {US['alt']}"); m.wait("^key Event.Down")

@case("keys that other programs send are counted and passed on")
def _(m):
    m.do("start Alt+Space"); m.wait("^live"); m.press("alt", "space"); m.wait("^key Event.Down"); m.up("alt", "space"); m.wait("^key Event.Up")
    m.mac("down 0 0 i"); m.wait("gets key 0"); m.do("stop"); m.wait("^log macin hotkey: 1 key events came from other programs, not from a keyboard$")
    m.press("alt", "space"); m.wait("gets key 49 down")

@case("the app in front is told, but no part of the system")
def _(m):
    m.wait("^front id=com.apple.TextEdit exe=TextEdit.app pid=501 path=/Applications/TextEdit.app$")
    m.mac("front 503"); m.none("^front"); m.do("front"); m.wait("^is front id=com.apple.TextEdit")
    m.mac("front 502"); m.wait("^front id=com.apple.mail"); m.mac("front 503"); m.mac("front 502"); m.none("^front")

@case("the keyboard does not wait for a busy main thread")
def _(m):
    m.do("start Alt+Space"); m.wait("^live"); m.mac("busy 1500"); m.sync(); m.do("esc on")
    a = time.monotonic(); m.press("alt", "space"); b = m.wait("^key Event.Down")
    if b - a > 0.2: raise Failed(f"{b - a:.2f} s")


# --- the paste

BACK = r"^mac board public.utf8-plain-text=user;public.html=<b>user</b>;org.nspasteboard.TransientType=;org.nspasteboard.AutoGeneratedType=\|public.file-url=file:///a$"
OURS = r"^mac board public.utf8-plain-text=\(promise\);org.nspasteboard.source=com.opentalk.OpenTalk;org.nspasteboard.AutoGeneratedType=;org.nspasteboard.ConcealedType=;org.nspasteboard.TransientType=$"
def kept(text): return rf"^mac board public.utf8-plain-text={text};org.nspasteboard.source=com.opentalk.OpenTalk;org.nspasteboard.AutoGeneratedType=;org.nspasteboard.ConcealedType=$"

@case("the text arrives and the whole clipboard comes back")
def _(m):
    m.do("prepare"); m.do("paste 1 restore héllo 👋"); m.wait(OURS); a = m.both("^mac app 501 pasted héllo 👋$", "^pasted 1 Outcome.Pasted"); b = m.wait(BACK)
    if not 0.40 < b - a < 0.60: raise Failed(f"restored after {b - a:.3f} s")
    m.none("cmd (down|up)")

@case("a slow app gets the time it needs", "set 501 read 800")
def _(m):
    m.do("paste 1 restore hi"); a = m.both("^mac app 501 pasted hi$", "^pasted 1 Outcome.Pasted"); b = m.wait(BACK)
    if b - a > 0.25: raise Failed(f"{b - a:.3f}")

@case("an app that hangs gets three seconds", "set 501 role -\nset 501 read 2000")
def _(m):
    m.do("paste 1 restore hi"); m.wait(OURS); time.sleep(0.05); m.mac("set 501 hangs 1"); m.both("^mac app 501 pasted hi$", "^pasted 1 Outcome.Pasted"); m.wait(BACK)

@case("without restore the text stays as plain data")
def _(m):
    m.do("paste 1 keep hi"); m.wait("^mac app 501 pasted hi$"); m.wait(kept("hi")); m.wait("^pasted 1 Outcome.Pasted"); m.none("^mac board", 0.8)

@case("a copy made meanwhile is never overwritten")
def _(m):
    m.do("paste 1 restore hi"); m.wait("^pasted 1 Outcome.Pasted"); m.mac("copy public.utf8-plain-text=new"); m.none("^mac board", 0.8)
    m.mac("board"); m.wait("^mac has public.utf8-plain-text=new$")

@case("nobody reads the text: no text field, and it stays", "set 501 read -1\nset 501 role AXGroup")
def _(m):
    a = time.monotonic(); m.do("paste 1 restore hi"); m.wait(kept("hi"), 3); b = m.wait("^pasted 1 Outcome.NoTextField")
    if not 0.9 < b - a < 1.6: raise Failed(f"{b - a:.2f} s")

@case("a button takes no text", "set 501 role AXButton")
def _(m):
    m.do("paste 1 restore hi"); m.wait(kept("hi")); m.wait("^pasted 1 Outcome.NoTextField"); m.none("pasted hi$")

@case("a clipboard tool that reads at once hides the reader: one second", "tool 1")
def _(m):
    m.do("paste 1 restore hi"); m.wait("^mac tool read hi"); a = m.both("^mac app 501 pasted hi", "^pasted 1 Outcome.Pasted"); b = m.wait(BACK)
    if not 0.9 < b - a < 1.15: raise Failed(f"{b - a:.3f}")

@case("two pastes in a row give back the first clipboard")
def _(m):
    m.do("paste 1 restore one"); m.wait("^pasted 1 Outcome.Pasted"); m.do("paste 2 restore two"); m.both("app 501 pasted two$", "^pasted 2 Outcome.Pasted"); m.wait(BACK); m.none("^mac board", 1)

@case("cancelled while a modifier is held", "hold 0x100000")
def _(m):
    m.do("paste 7 restore hi"); m.wait(OURS); m.do("cancel 7"); m.wait(BACK, 1); m.wait("^pasted 7 Outcome.Cancelled")

@case("a held modifier stops the paste after 1.5 s", "hold 0x100000")
def _(m):
    a = time.monotonic(); m.do("paste 7 restore hi"); m.wait(kept("hi")); b = m.wait('^pasted 7 Outcome.CopiedOnly.*Release the hotkey to paste')
    if not 1.4 < b - a < 2.3: raise Failed(f"{b - a:.2f} s")

@case("back to the target: activate, then Accessibility, then open", "set 501 act 0\nset 501 hidden 1\npopup 1")
def _(m):
    m.wait("^front"); m.do("aim"); m.wait("^aimed"); m.mac("front 502"); m.wait("^front id=com.apple.mail")
    m.do("pasteto 1 restore hi"); m.wait("^mac popup hidden"); m.wait("^mac unhide 501"); m.wait("^mac yield 501"); m.wait("^mac activate 501"); m.wait("^mac AXFrontmost 501"); m.both("^mac app 501 pasted hi", "^pasted 1 Outcome.Pasted")
    m.mac("set 501 ax 0"); m.mac("front 502"); m.wait("^front id=com.apple.mail"); m.do("pasteto 2 restore two"); m.wait("^mac open /Applications/TextEdit.app"); m.wait("^mac app 501 pasted two")
    m.wait("^pasted 2"); m.wait("^mac board"); m.mac("set 501 open 0"); m.mac("front 502"); m.wait("^front id=com.apple.mail"); m.do("pasteto 3 restore three"); m.wait(kept("three")); m.wait("^pasted 3 Outcome.CopiedOnly.*Text copied — could not return to the original window")

@case("a remote desktop gets the cmd key itself", "front 504")
def _(m):
    m.do("paste 1 restore hi"); m.wait("^mac cmd down"); m.both("^mac app 504 pasted hi", "^pasted 1 Outcome.Pasted")

@case("the paste key of a dvorak keyboard", "layout dvorak")
def _(m): m.do("paste 1 restore hi"); m.wait("^mac app 501 pasted hi"); m.wait(BACK)

@case("our own cmd+v is no hotkey")
def _(m):
    m.do("start Super"); m.wait("^live"); m.mac("front 504"); m.wait("^front"); m.do("paste 1 restore hi"); m.wait("^pasted 1 Outcome.Pasted"); m.none("^key")

@case("a clipboard we may not read: short text is typed, long text is left with the way out", "access 1")
def _(m):
    m.do("prepare"); m.do("paste 1 restore short text that is longer than one event 👋"); m.both("^mac app 501 typed short", "^pasted 1 Outcome.Pasted"); m.none("^mac board")
    m.do("paste 2 restore two\\nlines"); m.wait('^pasted 2 Outcome.CopiedOnly.*Text copied. To have it pasted, allow OpenTalk under Privacy & Security > Paste from Other Apps.'); m.none("^mac app 501")
    m.do("paste 3 keep two\\nlines"); m.both("^mac app 501 pasted two", "^pasted 3 Outcome.Pasted")

@case("a browser that loses the paste gets short text typed")
def _(m):
    m.wait("^front")
    for pid, version in (506, "155.0.1.2"), (507, "157.0.1.2"):
        app = m.folder / f"{pid}.app"
        (app / "Contents/Frameworks/Some Browser Framework.framework/Versions" / version).mkdir(parents=True)
        m.mac(f"app {pid} org.example.browser{pid} {app}"); m.mac(f"front {pid}"); m.wait(f"^front id=org.example.browser{pid}")
        m.do(f"paste {pid} restore hi"); m.both(f"^mac app {pid} {'typed' if pid == 506 else 'pasted'} hi$", f"^pasted {pid} Outcome.Pasted")

@case("an input method would compose what is typed, so it is not", "access 3\nmethod 1")
def _(m): m.do("paste 1 restore hi"); m.wait("^pasted 1 Outcome.CopiedOnly.*Paste from Other Apps"); m.none("typed")

@case("macOS older than 15.4 has no such rule", "version 15.3\naccess 2")
def _(m): m.do("paste 1 restore hi"); m.wait("^mac app 501 pasted hi"); m.wait(BACK)

@case("without the permission the text is left with the name of the pane", "allow 0\nversion 27.0")
def _(m): m.do("paste 1 restore hi"); m.wait(kept("hi")); m.wait("^pasted 1 Outcome.CopiedOnly.*Text copied — turn on Device Control and Data Access for OpenTalk")

@case("only chosen apps", "version 27.3\nonly com.apple.mail")
def _(m):
    m.do("start Alt+Space"); m.wait("^live")
    m.do("paste 1 restore hi"); m.wait("^pasted 1 Outcome.CopiedOnly.*Text copied — macOS does not let OpenTalk paste into this app")
    m.mac("front 502"); m.wait("^front id=com.apple.mail"); m.do("paste 2 keep hi"); m.both("^mac app 502 pasted hi", "^pasted 2 Outcome.Pasted")

@case("a clipboard over the limit is left alone", "copy public.data=*70000000")
def _(m): m.do("prepare"); m.do("paste 1 restore hi"); m.wait("^pasted 1 Outcome.ClipboardPreserved"); m.none("^mac board")

@case("a large picture keeps its tiff when both fit", "copy public.png=*1000;public.tiff=*20000000")
def _(m): m.do("prepare"); m.do("paste 1 restore hi"); m.wait("^pasted 1 Outcome.Pasted"); m.wait(r"^mac board public.png=\(1000\);public.tiff=\(20000000\)")

@case("only the raw twin of a picture pushes it over the limit", "copy public.png=*1000;public.tiff=*70000000")
def _(m): m.do("prepare"); m.do("paste 1 restore hi"); m.wait("^pasted 1 Outcome.Pasted"); m.wait(r"^mac board public.png=\(1000\);org")

@case("a lone file promise is not replaced", "copy com.apple.pasteboard.promised-file-url=x")
def _(m): m.do("paste 1 restore hi"); m.wait("^pasted 1 Outcome.ClipboardPreserved"); m.none("^mac board")

@case("a clipboard that cannot be written: the first one is still owed")
def _(m):
    m.do("paste 1 restore one"); m.wait("^pasted 1 Outcome.Pasted"); m.mac("busy 3000"); m.sync()
    m.do("paste 2 restore two"); m.wait("^pasted 2 Outcome.CopiedOnly.*Text could not be placed on the clipboard", 4); m.wait(BACK)

@case("a clipboard that refuses to be written", "nowrite 1")
def _(m): m.do("paste 1 restore hi"); m.wait("^pasted 1 Outcome.CopiedOnly.*Text could not be placed on the clipboard"); m.do("copy hi"); m.wait("^copied false")

@case("a main thread that is busy for long: the user's clipboard waits for it")
def _(m):
    m.do("paste 1 restore hi"); m.wait("^pasted 1 Outcome.Pasted"); m.mac("busy 4000"); m.wait(BACK, 6)

@case("a clipboard that does not come back is in the log, and the text outlives us")
def _(m):
    m.do("paste 1 restore hi"); m.wait("^pasted 1 Outcome.Pasted"); m.mac("busy 11500"); time.sleep(11.7)
    m.do("finish"); m.wait("^warning macin paste: could not restore the previous clipboard contents$", 3); m.wait("^finished"); m.mac("board"); m.wait("^mac has public.utf8-plain-text=hi;")

@case("copy and read")
def _(m):
    m.do("read"); m.wait("^read user$"); m.do("copy plain text"); m.wait(kept("plain text")); m.wait("^copied true"); m.do("read"); m.wait("^read plain text$")

@case("quitting right after a paste gives the clipboard back")
def _(m):
    m.do("paste 1 restore hi"); m.wait("^pasted 1 Outcome.Pasted"); a = time.monotonic(); m.do("finish"); m.wait(BACK); b = m.wait("^finished")
    if b - a > 1.0: raise Failed(f"{b - a:.2f} s")

@case("quitting in the middle of a paste takes a second at most, and the text stays", "set 501 role AXGroup\nset 501 read -1")
def _(m):
    m.do("paste 1 restore hi"); m.wait(OURS); time.sleep(0.1); m.mac("set 501 hangs 1"); m.sync(); a = time.monotonic(); m.do("finish"); b = m.wait("^finished")
    if b - a > 1.05: raise Failed(f"{b - a:.2f} s")
    m.mac("board"); m.wait("^mac has public.utf8-plain-text=hi;")

@case("quitting twice, and a paste after it")
def _(m):
    m.do("finish"); m.wait("^finished"); m.do("paste 1 restore hi"); m.wait("^pasted 1"); m.do("finish"); m.wait("^finished"); m.mac("board"); m.wait("^mac has public.utf8-plain-text=(user|hi);")

@case("nothing is left behind by many pastes")
def _(m):
    m.do("start Alt+Space"); m.wait("^live"); m.do("paste 1 restore hi"); m.wait("^pasted 1 Outcome.Pasted"); m.wait(BACK); time.sleep(0.2); a = m.alive()
    for i in range(2, 12): m.do("prepare"); m.do(f"paste {i} restore hi"); m.wait(f"^pasted {i} Outcome.Pasted"); m.press("alt", "space"); m.up("alt", "space"); m.wait("^key Event.Up")
    m.wait(BACK); time.sleep(0.2); b = m.alive()
    if a != b: raise Failed(f"before {a}\n        after {b}")


with tempfile.TemporaryDirectory(prefix="macin-") as d:
    work = pathlib.Path(args.keep or d)
    work.mkdir(parents=True, exist_ok=True)
    program = build(work)
    bad = 0
    for name, more, f in CASES:
        if args.k not in name: continue
        start = time.monotonic()
        m = Mac(work, more + "\n")
        try:
            try: f(m)
            finally: m.end()
            print(f"ok     {time.monotonic() - start:4.1f} s  {name}", flush=True)
        except (Failed, BrokenPipeError) as e:
            bad += 1
            print(f"FAILED {time.monotonic() - start:4.1f} s  {name}\n        {e}", flush=True)
    if bad: sys.exit(f"{bad} failed")
    print("all ok")
