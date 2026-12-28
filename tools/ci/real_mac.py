"""Builds macsys.main and macin.main, drives them on a real Mac and compares what they say with what macOS says.

    python3 tools/ci/real_mac.py [-k TEXT] [-v] [--all] [--here]

This is what `blood test` cannot do: two processes that talk to each other, a main thread that runs its loop, and an
app with permissions of its own. Everything is put back afterwards, but for some seconds the default keychain, the
default speaker, the clipboard and the app in front are others, so outside CI it wants --here.

Without the Accessibility permission, or without the loopback device BlackHole (tools/ci/prepare_mac.sh --loopback),
some cases cannot run and say so; with --all that is a failure.
"""
import argparse, contextlib, ctypes, os, pathlib, plistlib, re, shutil, signal, subprocess, sys, tempfile, threading, time

app = pathlib.Path(__file__).resolve().parents[2] / "app"
args = argparse.ArgumentParser()
args.add_argument("-k", default=""); args.add_argument("-v", action="store_true")
args.add_argument("--all", action="store_true"); args.add_argument("--here", action="store_true")
args = args.parse_args()


class Failed(Exception): pass


def run(*command, env=None, text=None, check=True):
    """What the command prints. 60 s at most."""
    r = subprocess.run([str(c) for c in command], env=env, input=text, capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=60)
    if check and r.returncode: raise Failed(f"{command[0]} {command[1] if len(command) > 1 else ''} ended with {r.returncode}: {r.stderr.strip() or r.stdout.strip()}")
    return r.stdout if r.returncode == 0 else ""


def eventually(what, seconds, f):
    """The first true answer of `f`."""
    end = time.monotonic() + seconds
    while True:
        got = f()
        if got: return got
        if time.monotonic() >= end: raise Failed(f"not within {seconds} s: {what}; the last answer was {got!r}")
        time.sleep(0.1)


def same(got, want, what):
    if got != want: raise Failed(f"{what}: {got!r} instead of {want!r}")


# --- macOS itself, asked without any code of ours

class Address(ctypes.Structure): _fields_ = [("selector", ctypes.c_uint32), ("scope", ctypes.c_uint32), ("element", ctypes.c_uint32)]
def four(s): return int.from_bytes(s.encode(), "big")


class Apple:
    P, I, U, B = ctypes.c_void_p, ctypes.c_int32, ctypes.c_uint32, ctypes.c_bool
    SIGNATURES = {
        "ApplicationServices": {
            "AXIsProcessTrusted": (B, []), "AXUIElementCreateApplication": (P, [I]), "AXUIElementCopyAttributeValue": (I, [P, P, P]),
            "CGEventCreateKeyboardEvent": (P, [P, ctypes.c_uint16, B]), "CGEventSetFlags": (None, [P, ctypes.c_uint64]), "CGEventPost": (None, [U, P]),
        },
        "CoreFoundation": {
            "CFRelease": (None, [P]), "CFStringCreateWithCString": (P, [P, ctypes.c_char_p, U]), "CFGetTypeID": (ctypes.c_ulong, [P]), "CFStringGetTypeID": (ctypes.c_ulong, []),
            "CFStringGetCString": (B, [P, ctypes.c_char_p, ctypes.c_long, U]),
            "CFNotificationCenterGetDistributedCenter": (P, []), "CFNotificationCenterPostNotification": (None, [P, P, P, P, B]),
        },
        "CoreAudio": {"AudioObjectGetPropertyData": (I, [U, P, U, P, P, P]), "AudioObjectSetPropertyData": (I, [U, P, U, P, U, P])},
    }
    UTF8 = 0x08000100

    def __init__(self):
        for framework, functions in self.SIGNATURES.items():
            library = ctypes.CDLL(f"/System/Library/Frameworks/{framework}.framework/{framework}")
            for name, (result, takes) in functions.items():
                f = getattr(library, name); f.restype, f.argtypes = result, takes
                setattr(self, name, f)

    @contextlib.contextmanager
    def string(self, s):
        r = self.CFStringCreateWithCString(None, s.encode(), self.UTF8)
        try: yield r
        finally: self.CFRelease(r)

    def key(self, code, down, flags=0):
        e = self.CGEventCreateKeyboardEvent(None, code, down)
        if not e: raise Failed("macOS made no key event")
        self.CGEventSetFlags(e, flags); self.CGEventPost(0, e); self.CFRelease(e)

    def announce(self, name):
        with self.string(name) as n: self.CFNotificationCenterPostNotification(self.CFNotificationCenterGetDistributedCenter(), n, None, None, True)

    def attribute(self, element, name):
        """A reference that the caller releases, or None."""
        out = ctypes.c_void_p()
        with self.string(name) as n: rc = self.AXUIElementCopyAttributeValue(element, n, ctypes.byref(out))
        return out.value if rc == 0 else None

    def focused(self, pid):
        """(role, text) of the control with the focus."""
        found = ["", ""]
        them = self.AXUIElementCreateApplication(pid)
        element = self.attribute(them, "AXFocusedUIElement")
        for i, name in enumerate(("AXRole", "AXValue")):
            value = self.attribute(element, name) if element else None
            if not value: continue
            text = ctypes.create_string_buffer(65536)
            if self.CFGetTypeID(value) == self.CFStringGetTypeID() and self.CFStringGetCString(value, text, 65536, self.UTF8): found[i] = text.value.decode()
            self.CFRelease(value)
        if element: self.CFRelease(element)
        self.CFRelease(them)
        return tuple(found)

    def sound(self, device, selector, scope, element=0, kind=ctypes.c_uint32):
        """A property of an audio object, or None."""
        value = kind(); size = ctypes.c_uint32(ctypes.sizeof(value))
        rc = self.AudioObjectGetPropertyData(device, ctypes.byref(Address(four(selector), four(scope), element)), 0, None, ctypes.byref(size), ctypes.byref(value))
        return value.value if rc == 0 else None

    def set_sound(self, device, selector, scope, element, value):
        rc = self.AudioObjectSetPropertyData(device, ctypes.byref(Address(four(selector), four(scope), element)), 0, None, ctypes.sizeof(value), ctypes.byref(value))
        if rc: raise Failed(f"'{selector}' of device {device} cannot be set: {rc}")

    def speaker(self): return self.sound(1, "dOut", "glob")
    def loudness(self, device): return [self.sound(device, "mute", "outp")] + [self.sound(device, "volm", "outp", e, ctypes.c_float) for e in range(3)]

    def name(self, device):
        s = self.sound(device, "lnam", "glob", 0, ctypes.c_void_p)
        if not s: return ""
        text = ctypes.create_string_buffer(1024)
        self.CFStringGetCString(s, text, 1024, self.UTF8); self.CFRelease(s)
        return text.value.decode()

    def loopback(self):
        many = (ctypes.c_uint32 * 64)(); size = ctypes.c_uint32(ctypes.sizeof(many))
        rc = self.AudioObjectGetPropertyData(1, ctypes.byref(Address(four("dev#"), four("glob"), 0)), 0, None, ctypes.byref(size), many)
        devices = many[:size.value // 4] if rc == 0 else []
        return next((d for d in devices if "BlackHole" in self.name(d)), None)


# --- the programs

class Program:
    """One of ours, driven by lines. `say`: writes a line to it; `lines`: yields what it prints; `ended`: waits for the end."""
    def __init__(self, name, say, lines, ended, kill):
        self.name, self.say, self.ended, self.kill = name, say, ended, kill
        self.lines, self.at, self.new = [], 0, threading.Condition()
        threading.Thread(target=self.read, args=(lines,), daemon=True).start()

    def read(self, lines):
        for line in lines:
            with self.new: self.lines.append(line.rstrip("\n")); self.new.notify_all()
            if args.v: print(f"      {self.name}: {line.rstrip()}", flush=True)

    def do(self, line):
        if args.v: print(f"      {self.name} < {line}", flush=True)
        try: self.say(line + "\n")
        except BrokenPipeError: raise Failed(f"{self.name} has ended; it said:{self.rest(0)}") from None

    def rest(self, since): return "".join(f"\n            {line}" for line in self.lines[since:]) or " nothing"

    def wait(self, pattern, seconds=10):
        """The next line that matches; what lies before it is over."""
        end = time.monotonic() + seconds
        with self.new:
            while True:
                for i in range(self.at, len(self.lines)):
                    if re.search(pattern, self.lines[i]): self.at = i + 1; return self.lines[i]
                left = end - time.monotonic()
                if left <= 0: raise Failed(f"{self.name} did not say {pattern!r} within {seconds} s, but:{self.rest(self.at)}")
                self.new.wait(left)

    def ask(self, line, pattern, seconds=10): self.do(line); return self.wait(pattern, seconds)

    def none(self, pattern, seconds):
        time.sleep(seconds)
        with self.new:
            for line in self.lines[self.at:]:
                if re.search(pattern, line): raise Failed(f"{self.name} said {line!r}")

    def quit(self):
        self.do("quit")
        code = self.ended(10)
        if code != 0: raise Failed(f"{self.name} " + ("did not end within 10 s" if code is None else f"ended with {code}") + f"; it said:{self.rest(0)}")


class Bench:
    """One case: a folder of its own as home, and the programs it started."""
    def __init__(self, work):
        self.home = pathlib.Path(tempfile.mkdtemp(dir=work)).resolve()
        self.running = []

    def env(self, alone):
        env = {k: v for k, v in os.environ.items() if not k.startswith("OPENTALK_")}
        return env | {"HOME": str(self.home)} | ({"OPENTALK_HOME": str(self.home / "data")} if alone else {})

    def start(self, name, alone=True):
        """`alone`: with OPENTALK_HOME, so without a keychain and without launch at login."""
        p = subprocess.Popen([built[name]], env=self.env(alone), stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace")
        def say(line): p.stdin.write(line); p.stdin.flush()
        def ended(seconds):
            try: return p.wait(seconds)
            except subprocess.TimeoutExpired: return None
        def kill():
            if p.poll() is None: p.kill()
            p.wait(10)
        program = Program(name, say, p.stdout, ended, kill)
        program.pid = p.pid
        self.running.append(program)
        return program

    def open(self, name):
        """As an app of its own, opened like one from the Finder: then no permission of the terminal or the runner counts."""
        bundle = self.home / "Refused.app"
        (bundle / "Contents/MacOS").mkdir(parents=True)
        shutil.copy(built[name], bundle / "Contents/MacOS/refused")
        with open(bundle / "Contents/Info.plist", "wb") as f:
            plistlib.dump({"CFBundleIdentifier": "com.opentalk.test.refused", "CFBundleName": "Refused", "CFBundleExecutable": "refused", "CFBundlePackageType": "APPL", "LSUIElement": True}, f)
        run("/usr/bin/codesign", "--force", "--sign", "-", bundle)
        orders, said, errors = self.home / "orders", self.home / "said", self.home / "errors"
        os.mkfifo(orders); said.touch(); errors.touch()
        write = os.fdopen(os.open(orders, os.O_RDWR), "w", encoding="utf-8")  # also for reading: opening must not wait
        opener = subprocess.Popen(["/usr/bin/open", "-n", "-g", "-W", "--stdin", orders, "--stdout", said, "--stderr", errors, bundle], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        over = threading.Event()
        def lines():
            with open(said, encoding="utf-8", errors="replace") as f:
                part = ""
                while not over.is_set():
                    part += f.readline()
                    if part.endswith("\n"): yield part; part = ""
                    else: time.sleep(0.05)
        def say(line): write.write(line); write.flush()
        def ended(seconds):
            try: return opener.wait(seconds)
            except subprocess.TimeoutExpired: return None
        def kill():
            subprocess.run(["/usr/bin/pkill", "-KILL", "-f", str(bundle)], check=False)
            if opener.poll() is None: opener.kill()
            opener.wait(10); over.set(); write.close()
        program = Program(name + " as an app", say, lines(), ended, kill)
        self.running.append(program)
        return program

    def close(self):
        for p in self.running: p.kill()


CASES = []
def case(name, needs=""):
    def add(f): CASES.append((name, needs, f)); return f
    return add


# --- one instance, and orders from another process

@case("the second start is told that it is one, and its orders arrive in the first")
def _(b):
    first, second = b.start("macsys"), b.start("macsys")
    second.ask("send toggle", "^answer .*None")
    first.ask("claim", "^claim .*First"); first.wait("^event .*PermissionsChanged")
    second.ask("claim", "^claim .*Taken")
    first.do("phase 3")
    # Another thread of the first writes the phase, so it can come a moment later.
    eventually("the phase is 3", 5, lambda: re.search(r"\b3\b", second.ask("send phase", "^answer")))
    second.ask("send toggle", r"^answer .*\b0\b"); first.wait("^event .*Order.*Toggle")
    second.ask("send home", r"^answer .*\b0\b"); first.wait("^event .*Order.*OpenHome")
    first.none("^event .*Order", 0.5)
    first.ask("release", "^released")
    second.ask("claim", "^claim .*First")
    first.quit(); second.quit()

@case("the name is free again when the process that had it was killed")
def _(b):
    first, second = b.start("macsys"), b.start("macsys")
    first.ask("claim", "^claim .*First")
    first.kill()
    eventually("the name is free", 5, lambda: "First" in second.ask("claim", "^claim"))
    second.quit()

@case("news of the system, and SIGTERM, become events")
def _(b):
    m = b.start("macsys")
    m.ask("claim", "^claim .*First"); m.wait("^event .*PermissionsChanged")
    # The main thread registers for these a moment after the claim.
    def heard():
        apple.announce("AppleInterfaceThemeChangedNotification")
        try: return m.wait("^event .*ThemeChanged", 1)
        except Failed: return None
    eventually("a new theme is announced", 10, heard)
    os.kill(m.pid, signal.SIGTERM); m.wait("^event .*SessionEnds")
    m.quit()


# --- permissions and the event tap

@case("what we say about the permission is what macOS says")
def _(b):
    m, k = b.start("macsys"), b.start("macin")
    trusted = apple.AXIsProcessTrusted()
    says = m.ask("consent", "^consent")
    if ("control: Access.Granted" in says) != trusted: raise Failed(f"macOS trusts this run: {trusted}, but: {says}")
    if not re.search(r"pane: \"?(Accessibility|Device Control|System & App)", says): raise Failed(f"no pane: {says}")
    k.ask("start F13", "^live$" if trusted else "^lost macOS has not allowed OpenTalk to control this Mac$")
    k.none("^(live|lost)", 2.5)
    m.quit(); k.quit()

@case("an app without the permission gets no event tap, says so once, and lives on")
def _(b):
    k = b.open("macin")
    k.ask("start F13", "^lost macOS has not allowed OpenTalk to control this Mac$", 30)
    k.none("^(live|lost|warning)", 5)
    k.ask("front", "^is front")
    k.quit()

@case("a key that is pressed goes through our tap", needs="control")
def _(b):
    F13 = 0x69
    k = b.start("macin")
    k.ask("start F13", "^live$")
    for _ in range(3):
        apple.key(F13, True); k.wait("^key .*Down")
        apple.key(F13, False); k.wait("^key .*Up")
    k.do("stop"); time.sleep(0.5)
    apple.key(F13, True); apple.key(F13, False); k.none("^key", 0.5)
    k.quit()


# --- the clipboard and the paste

def pasteboard(text=None):
    env = dict(os.environ, LC_ALL="en_US.UTF-8")
    return run("/usr/bin/pbpaste", env=env) if text is None else run("/usr/bin/pbcopy", env=env, text=text)

@contextlib.contextmanager
def clipboard(text):
    """Only text comes back: this is for a runner."""
    before = pasteboard()
    pasteboard(text)
    try: yield
    finally: pasteboard(before)

@case("copied text reaches other programs and outlives ours")
def _(b):
    with clipboard("from pbcopy: ä👋"):
        k = b.start("macin")
        k.ask("read", "^read from pbcopy: ä👋$")
        k.ask("copy from OpenTalk: ö👋", "^copied true")
        same(pasteboard(), "from OpenTalk: ö👋", "pbpaste")
        k.ask("finish", "^finished"); k.quit()
        same(pasteboard(), "from OpenTalk: ö👋", "pbpaste after the end")

@case("a dictated text arrives in TextEdit, and the clipboard comes back", needs="control")
def _(b):
    note = b.home / "note.txt"; note.touch()
    def editors(): return set(run("/usr/bin/pgrep", "-x", "TextEdit", check=False).split())
    before = editors()
    k = b.start("macin")
    ours = set()
    with clipboard("the user's text"):
        try:
            run("/usr/bin/open", "-n", "-F", "-b", "com.apple.TextEdit", note)
            ours = eventually("TextEdit starts", 30, lambda: editors() - before)
            pid = int(next(iter(ours)))
            eventually("TextEdit is in front", 30, lambda: f"pid={pid} " in k.ask("front", "^is front"))
            eventually("its text has the focus", 30, lambda: apple.focused(pid)[0] == "AXTextArea")
            k.ask("paste 1 restore Grüße 👋 aus OpenTalk", r"^pasted 1 Outcome\.Pasted", 15)
            eventually("the text is in TextEdit", 5, lambda: "Grüße 👋 aus OpenTalk" in apple.focused(pid)[1])
            eventually("the clipboard is back", 5, lambda: pasteboard() == "the user's text")
        finally:
            for p in ours: os.kill(int(p), signal.SIGKILL)  # asks no questions about the document
    k.quit()


# --- sound

@case("muting is heard by macOS, and a new start undoes the mute of one that was killed", needs="sound")
def _(b):
    speaker, device = apple.speaker(), apple.loopback()
    apple.set_sound(1, "dOut", "glob", 0, ctypes.c_uint32(device))
    try:
        eventually("BlackHole is the speaker", 5, lambda: apple.speaker() == device)
        before = apple.loudness(device)
        if before[0] == 1: raise Failed("BlackHole is muted already")
        def silent(): now = apple.loudness(device); return now[0] == 1 or not any(v and v > 0.001 for v in now[1:])
        def restored(): return [round(v, 2) if v is not None else None for v in apple.loudness(device)] == [round(v, 2) if v is not None else None for v in before]
        try:
            first = b.start("macsys")
            marker = first.ask("mute", "^marker ")[len("marker "):]
            same(first.wait("^(muted|not muted)"), f"muted {marker}", "the answer")
            if not silent(): raise Failed(f"not silent: {apple.loudness(device)}")
            first.ask("unmute", "^unmuted true"); eventually(f"loud again as before: {before}", 2, restored)
            marker = first.ask("mute", "^marker ")[len("marker "):]; first.wait("^muted "); first.kill()
            if not silent(): raise Failed(f"not silent: {apple.loudness(device)}")
            second = b.start("macsys")
            second.ask(f"unmute {marker}", "^unmuted true"); eventually(f"loud again as before: {before}", 2, restored)
            second.quit()
        finally:
            if silent():
                if before[0] is not None: apple.set_sound(device, "mute", "outp", 0, ctypes.c_uint32(0))
                for e, v in enumerate(before[1:]):
                    if v is not None: apple.set_sound(device, "volm", "outp", e, ctypes.c_float(v))
    finally:
        if speaker: apple.set_sound(1, "dOut", "glob", 0, ctypes.c_uint32(speaker))


# --- small things

@case("app icons have pixels, and an app is found by the name of its bundle")
def _(b):
    m = b.start("macsys")
    for what in ("/System/Library/CoreServices/Finder.app", "Finder.app", "TextEdit.app"):
        icon = re.match(r"icon (.+) (\d+) (\d+) (\d+)$", m.ask(f"icon {what}", "^(icon|no icon)", 20))
        if not icon: raise Failed(f"{what}: {m.lines[-1]}")
        name, side, size, solid = icon[1], int(icon[2]), int(icon[3]), int(icon[4])
        same((name, side, size), (what.split("/")[-1].removesuffix(".app"), 32, 32 * 32 * 4), what)
        if solid < 200: raise Failed(f"{what}: only {solid} of 1024 pixels have a colour")
    m.ask("icon /Applications/No such app.app", "^no icon$"); m.ask("icon No such app.app", "^no icon$")
    m.quit()

@case("launch at login is a file that launchd understands, and it follows the app")
def _(b):
    agent = b.home / "Library/LaunchAgents/com.opentalk.OpenTalk.login.plist"
    m = b.start("macsys", alone=False)
    m.ask("login", r"^login .*\.Off$")
    m.ask("login on", r"^login .*\.On$")
    run("/usr/bin/plutil", "-lint", agent)
    with open(agent, "rb") as f: says = plistlib.load(f)
    same(says["ProgramArguments"], [str(pathlib.Path(built["macsys"]).resolve()), "--hidden"], "ProgramArguments")
    same((says["Label"], says["RunAtLoad"]), ("com.opentalk.OpenTalk.login", True), "the agent")
    agent.write_text(agent.read_text("utf-8").replace("macsys</string>", "moved</string>"), "utf-8")
    m.ask("login sync", r"^login .*\.On$")
    with open(agent, "rb") as f: same(plistlib.load(f), says, "after the app was moved")
    m.ask("login off", r"^login .*\.Off$")
    same(os.listdir(agent.parent), [], "the folder of agents")
    m.quit()


# --- the keychain; last, because a locked one can leave a question of macOS on the screen for a moment

@contextlib.contextmanager
def keychain(b):
    """Another default keychain for this user, or only for the home of `b` if macOS goes by HOME."""
    env = b.env(alone=False)
    def security(*a, check=True, env=env): return run("/usr/bin/security", *a, env=env, check=check)
    def state(env): return [re.findall(r'"([^"]+)"', security(what, "-d", "user", check=False, env=env)) for what in ("default-keychain", "list-keychains")]
    for folder in ("Keychains", "Preferences"): (b.home / "Library" / folder).mkdir(parents=True, exist_ok=True)
    before, users = state(env), state(None)
    path = str(b.home / "test.keychain-db")
    try:
        security("create-keychain", "-p", "test", path); security("set-keychain-settings", path); security("unlock-keychain", "-p", "test", path)
        security("list-keychains", "-d", "user", "-s", path); security("default-keychain", "-d", "user", "-s", path)
        same(state(env), [[path], [path]], "the default keychain and the list")
        yield path, security
    finally:
        if before[0]: security("default-keychain", "-d", "user", "-s", before[0][0], check=False)
        security("list-keychains", "-d", "user", "-s", *before[1], check=False)
        security("delete-keychain", path, check=False)
        security("list-keychains", "-d", "user", "-s", *before[1], check=False)
        same(state(None), users, "the user's keychains after the test")

@case("saved values survive a restart through the keychain, and a locked one stops nobody")
def _(b):
    with keychain(b) as (path, security):
        find = ("find-generic-password", "-s", "com.opentalk.OpenTalk", "-a", "secrets.json master key", path)
        m = b.start("macsys", alone=False)
        m.ask("keys", r"^keys .*Ready \[\]")
        if security(*find, check=False): raise Failed("a look made a key")
        m.ask("set groq gsk-value-of-a-test", "^(set|not set.*)$"); same(m.lines[-1], "set", "the answer")
        m.ask("get groq", "^value gsk-value-of-a-test$"); m.quit()
        security(*find)
        stored = (b.home / "Library/Application Support/OpenTalk/secrets.json").read_text("utf-8")
        if "groq" not in stored or "gsk-value" in stored: raise Failed(f"secrets.json has {stored}")
        # Another process of the same program: macOS must not ask, and the key must be the same.
        m = b.start("macsys", alone=False)
        m.ask("get groq", "^value gsk-value-of-a-test$"); m.ask("keys", "^keys .*Ready"); m.quit()
        # Locked: the first answer comes without a dialog, and the end does not wait for the one that follows.
        security("lock-keychain", path)
        m = b.start("macsys", alone=False)
        # Where macOS can show no dialog, as on a machine without a screen, its question may already have ended with a no.
        m.ask("get groq", "^value -$"); m.ask("keys", "^keys .*(Asking|Refused .*access to the keychain)"); m.quit()


def build(folder):
    env = dict(os.environ, PATH=f"{pathlib.Path.home()}/.blood/bin:{os.environ['PATH']}")
    for name in ("macsys", "macin"):
        to = folder / name
        r = subprocess.run(["blood", "build", f"{name}.main.main", "-o", str(to)], cwd=app, env=env, capture_output=True, text=True, timeout=900)
        if r.returncode or not to.exists(): sys.exit(f"{name} was not built, exit code {r.returncode}\n{r.stdout[-3000:]}{r.stderr[-6000:]}")
        built[name] = str(to)

if sys.platform != "darwin": sys.exit("this is for macOS")
if not (args.here or os.environ.get("CI") == "true"): sys.exit("this changes the default keychain, the speaker, the clipboard and the app in front for some seconds; with --here it runs on this Mac")
built, apple = {}, Apple()
have = {"": True, "control": apple.AXIsProcessTrusted(), "sound": bool(apple.loopback())}
LACKS = {"control": "this run has no Accessibility permission", "sound": "there is no BlackHole device"}
bad = missed = 0
with tempfile.TemporaryDirectory(prefix="real-mac-") as d:
    work = pathlib.Path(d)
    build(work)
    for name, needs, f in CASES:
        if args.k not in name: continue
        if not have[needs]:
            missed += 1
            print(f"NOT RUN {name}: {LACKS[needs]}", flush=True)
            continue
        start = time.monotonic()
        b = Bench(work)
        try:
            try: f(b)
            finally: b.close()
            print(f"ok     {time.monotonic() - start:4.1f} s  {name}", flush=True)
        except (Failed, OSError, subprocess.SubprocessError) as e:
            bad += 1
            print(f"FAILED {time.monotonic() - start:4.1f} s  {name}\n        {e}", flush=True)
if bad or (missed and args.all): sys.exit(f"{bad} failed, {missed} not run")
print(f"all ok, {missed} not run")
