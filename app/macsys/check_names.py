"""Compares every macOS name this package uses with the bindings that objc2 generated from Apple's headers.

    python3 app/macsys/check_names.py [CARGO_REGISTRY_SRC]

Blood sends a selector as it is written: a wrong one, or a wrong type, is only noticed when a Mac runs it.
So this checks, against the crates that cargo has downloaded (default: ~/.cargo/registry/src/*): that every C
function, class, selector and exported variable exists, that functions and selectors take and give the same machine
types, that structs have the same fields, and that numbers and text constants are those of Apple's headers. What the
crates do not have is in OTHER below, with where its signature comes from. Also: every symbol is in package.blood,
every one there is used, and every callback is kept by `keep_callbacks`.

Needs no Mac and proves nothing about how macOS behaves.
"""
import functools, pathlib, re, sys

here = pathlib.Path(__file__).resolve().parent
given = sys.argv[1:] or [str(p) for p in (pathlib.Path.home() / ".cargo/registry/src").glob("*")]
crates = [p for root in given for p in sorted(pathlib.Path(root).glob("*")) if re.match(r"(objc2|dispatch2|block2|libc-0|security-framework-sys)", p.name)]
if not any(p.name.startswith("objc2-app-kit") for p in crates): sys.exit("no objc2 crates found; run `cargo fetch` in a project that uses them")
def read(keep):
    text = "\n".join(f.read_text("utf-8", "replace") for p in crates for f in sorted((p / "src").rglob("*.rs")) if keep(p, f))
    return re.sub(r"(?m)^\s*//.*$", "", text)
rust = read(lambda p, f: not p.name.startswith("libc-"))
libc = read(lambda p, f: p.name.startswith("libc-") and ("apple" in f.parts or f.parent.name == "unix"))
blood = {f.name: f.read_text("utf-8") for f in sorted(here.glob("*.blood")) if not f.name.endswith("_tests.blood")}
manifest = blood.pop("package.blood")
whole = "\n".join(blood.values())

# Name: (argument types, result, source). "p" = 64 bits, "i32/16/8" = integers, "" = none.
OTHER = {
    "notify_register_file_descriptor": ("p p i32 p", "i32", "notify.h"),
    "notify_cancel": ("i32", "i32", "notify.h"),
    "objc_autoreleasePoolPush": ("", "p", "the Objective-C runtime's ABI (clang: AutomaticReferenceCounting)"),
    "objc_autoreleasePoolPop": ("p", "", "the Objective-C runtime's ABI (clang: AutomaticReferenceCounting)"),
    "objc_retain": ("p", "p", "the Objective-C runtime's ABI (clang: AutomaticReferenceCounting)"),
    "CFDataGetBytes": ("p p p p", "", "CFData.h; a CFRange is passed as its two words on both processors"),
    "AXIsProcessTrustedWithOptions": ("p", "i8", "HIServices/AXUIElement.h"),
}
OTHER_VARIABLES = {
    "kCFTypeDictionaryKeyCallBacks": "CFDictionary.h", "kCFTypeDictionaryValueCallBacks": "CFDictionary.h",
    "_NSConcreteGlobalBlock": "the ABI of blocks (clang: Block-ABI-Apple)", "_dispatch_main_q": "dispatch/queue.h",
}
# Who gets each selector. The first class that has the method counts.
RECEIVER = {
    "NSArray": "count objectAtIndex:",
    "NSURL": "path",
    "NSWorkspace": "sharedWorkspace notificationCenter iconForFile: runningApplications",
    "NSNotificationCenter": "addObserverForName:object:queue:usingBlock:",
    "NSNotification": "name",
    "NSRunningApplication": "bundleURL",
    "NSImage": "CGImageForProposedRect:context:hints:",
    "NSFileManager": "defaultManager displayNameAtPath:",
    "NSProcessInfo": "processInfo beginActivityWithOptions:reason:",
    "NSBundle": "mainBundle objectForInfoDictionaryKey:",
    "AVCaptureDevice": "authorizationStatusForMediaType: requestAccessForMediaType:completionHandler:",
    "SMAppService": "statusForLegacyURL: openSystemSettingsLoginItems",
}
RECEIVER = {sel: cls for cls, sels in RECEIVER.items() for sel in sels.split()}
def four(s): return int.from_bytes(s.encode(), "big")
# (as in our source, the name in the bindings, value). `Type.Member` or a constant.
NUMBERS = [
    ("s == 2 // SMAppService", "SMAppServiceStatus.RequiresApproval", 2),
    ("space, 1) // kCGImageAlpha", "CGImageAlphaInfo.PremultipliedLast", 1), ("G.quality(canvas, 3)", "CGInterpolationQuality.High", 3),
    ("0x00EFFFFF", "NSActivityOptions.UserInitiatedAllowingIdleSystemSleep", 0x00EFFFFF),
    ("n, 0, 4) // DeliverImmediately", "CFNotificationSuspensionBehavior.DeliverImmediately", 4),
    ("match s { 3 => .Granted", "AVAuthorizationStatus.Authorized", 3), ("0 => .NotAsked", "AVAuthorizationStatus.NotDetermined", 0),
    ("P.tap(1, 1, 0, 1,", "CGEventTapLocation.SessionEventTap", 1), ("P.tap(1, 1, 0, 1,", "CGEventTapPlacement.TailAppendEventTap", 1), ("P.tap(1, 1, 0, 1,", "CGEventTapOptions.Default", 0),
    ("UTF8: u32 = 0x08000100", "CFStringBuiltInEncodings.EncodingUTF8", 0x08000100),
    ("SYSTEM: u32 = 1", "kAudioObjectSystemObject", 1),
    ("GLOBAL: u32 = 0x676c6f62", "kAudioObjectPropertyScopeGlobal", four("glob")), ("OUTPUT: u32 = 0x6f757470", "kAudioObjectPropertyScopeOutput", four("outp")),
    ("0x644f7574", "kAudioHardwarePropertyDefaultOutputDevice", four("dOut")), ("0x75696420", "kAudioDevicePropertyDeviceUID", four("uid ")),
    ("0x75696464", "kAudioHardwarePropertyTranslateUIDToDevice", four("uidd")), ("0x6d757465", "kAudioDevicePropertyMute", four("mute")),
    ("0x766f6c6d", "kAudioDevicePropertyVolumeScalar", four("volm")), ("0x766d7663", "kAudioHardwareServiceDeviceProperty_VirtualMainVolume", four("vmvc")),
    ("0x64496e20", "kAudioHardwarePropertyDefaultInputDevice", four("dIn ")), ("0x64657623", "kAudioHardwarePropertyDevices", four("dev#")),
    ("0x73727374", "kAudioHardwarePropertyServiceRestarted", four("srst")),
]
STRUCTS = {"Context": "CFMessagePortContext", "Addr": "AudioObjectPropertyAddress", "Rect": "f64 f64 f64 f64"}

bad = []
def check(ok, what):
    if not ok: bad.append(what)
    return ok


def closing(text, at, opens, closes):
    """The place behind the bracket that closes the one before `at`."""
    depth = 1
    while depth: depth += {opens: 1, closes: -1}.get(text[at], 0); at += 1
    return at


def split(args):
    """`a, b<c, d>` as its parts."""
    out, depth, cur = [], 0, ""
    for i, c in enumerate(args):
        if c in "(<[{": depth += 1
        elif c in ")]}" or (c == ">" and args[i - 1] != "-"): depth -= 1
        if c == "," and depth == 0: out.append(cur); cur = ""
        else: cur += c
    return [x.strip() for x in out + [cur] if x.strip()]


KNOWN = {"i8": "i8", "u8": "i8", "bool": "i8", "Bool": "i8", "Boolean": "i8", "c_uchar": "i8", "u16": "i16", "c_short": "i16", "u32": "i32", "i32": "i32", "c_int": "i32", "c_uint": "i32",
         "i64": "i64", "u64": "i64", "isize": "i64", "usize": "i64", "NSInteger": "i64", "NSUInteger": "i64", "c_long": "i64", "c_ulong": "i64", "f32": "f32", "f64": "f64",
         "c_double": "f64", "CGFloat": "f64", "()": "", "pid_t": "i32", "OSStatus": "i32", "size_t": "i64", "dispatch_function_t": "p", "CGRect": "Rect", "sighandler_t": "p", "nfds_t": "i32"}
ALIAS = {m[1]: m[2] for text in (libc, rust) for m in re.finditer(r"\bpub struct (\w+)\(\s*(?:pub )?([\w:]+)\s*,?\s*\)", text)}
ALIAS |= {m[1]: m[2] for text in (libc, rust) for m in re.finditer(r"\bpub type (\w+)\s*=\s*([^;]+);", text)}
@functools.cache
def machine(t):
    """The machine type of a Rust type."""
    t = re.sub(r"\bunsafe\b|\bdyn\b", "", t).strip()
    if t.startswith(("&", "*")): return "p"
    m = re.match(r"(?:\w+::)*Option<(.*)>$", t, re.S)
    if m: return machine(m[1])
    if re.match(r"(?:\w+::)*(NonNull|Retained|CFRetained|DispatchRetained|Box)<", t) or "extern" in t: return "p"
    t = t.split("::")[-1]
    if t in KNOWN: return KNOWN[t]
    return machine(ALIAS[t]) if t in ALIAS else f"unknown:{t}"

OUR_TYPES = {"u8": "i8", "bool": "i8", "i16": "i16", "u16": "i16", "u32": "i32", "i32": "i32", "u64": "p", "i64": "p", "f32": "f32", "f64": "f64", "Obj": "p", "Cls": "p"}
def ours(t, how=""):
    """The machine type of one of ours. A struct is passed by its address unless it is moved."""
    t = t.strip()
    m = re.match(r"Option<(.*)>$", t)
    if m: return ours(m[1])
    if "@ptr" in how or "mut" in how.split() or t.startswith("std."): return "p"
    t = t.removeprefix("macsys.").split(".")[-1]
    if t in OUR_TYPES: return OUR_TYPES[t]
    return t if "move" in how.split() else "p" if t in STRUCTS else f"unknown:{t}"
def same(a, b): return a.replace("i64", "p") == b.replace("i64", "p")


def our_functions():
    """(attribute, symbol, service, name, argument types, result) of everything in our extern services."""
    for source in blood.values():
        for s in re.finditer(r"extern service (\w+) \{", source):
            for line in re.split(r"\n", source[s.end():closing(source, s.end(), "{", "}") - 1]):
                line = line.split(" // ")[0].strip()
                m = re.match(r'(?:@(\w+)\("([^"]+)"\) )?(?:pub |priv )?fn (\w+)\(', line)
                if not m:
                    check(not line or line.startswith("//"), f"not understood: {line}")
                    continue
                end = closing(line, m.end(), "(", ")")
                rest = re.match(r'(?: -> (.+?))?(?: fails \{[^}]*\})?(?: = "([^"]+)")?$', line[end:])
                pairs = [(a.split(":", 1)) for a in split(line[m.end():end - 1])]
                yield m[1], m[2] or rest[2], s[1], m[3], [ours(t, left) for left, t in pairs], ours(rest[1]) if rest[1] else ""


def c_signatures(name):
    for text in (rust, libc):
        for m in re.finditer(rf"\bfn {name}\s*\(", text):
            i = closing(text, m.end(), "(", ")")
            args = [machine(a.split(":", 1)[1]) for a in split(text[m.end():i - 1]) if ":" in a]
            r = re.match(r"\s*->\s*([^;{]+)[;{]", text[i:])
            yield args, machine(r[1]) if r else "", "..." in text[m.end():i - 1]


def methods(cls, sel):
    """The signatures of `sel` in the impl blocks of a class."""
    for b in re.finditer(rf"(?m)^ *impl(?:<[^{{\n]*?>)? {cls}(?:<[^{{\n]*?>)? \{{", rust):
        block = rust[b.end():closing(rust, b.end(), "{", "}")]
        for m in re.finditer(rf"method\({re.escape(sel)}\)\)\]", block):
            f = re.search(r"\bfn \w+(?:<[^(]*>)?\s*\(", block[m.end():])
            start = m.end() + f.end()
            j = closing(block, start, "(", ")")
            args = [a for a in split(block[start:j - 1]) if not re.match(r"&?(mut )?self$|_?mtm\b", a)]
            r = re.match(r"\s*->\s*([^;{]+?)\s*(?:where[^;{]*)?[;{]", block[j:])
            yield [machine(a.split(":", 1)[1]) for a in args], machine(r[1]) if r else "", False


counts = dict.fromkeys(("C functions", "selectors", "classes", "variables", "structs", "numbers", "callbacks"), 0)
def matches(what, args, result, candidates):
    candidates = list(candidates)
    if not check(candidates, f"{what}: not found"): return
    fits = any((len(a) == len(args) or more) and all(same(x, y) for x, y in zip(a, args)) and same(r, result) for a, r, more in candidates)
    check(fits, f"{what}: we have ({' '.join(args)}) -> {result or 'nothing'}, Apple has " + " or ".join(sorted({f"({' '.join(a)}) -> {r or 'nothing'}" for a, r, _ in candidates})))

keep = re.search(r"pub fn keep_callbacks.*?\n\}", whole, re.S)[0]
used = set()
for kind, symbol, service, name, args, result in our_functions():
    used.add(symbol)
    check(len(re.findall(rf"\b{service}\.{name}\(", whole)) > 0, f"{service}.{name} is not used")
    if kind == "objc_class":
        counts["classes"] += 1
        check(re.search(rf"pub struct {symbol}\b", rust), f"class {symbol}: not found")
    elif kind == "objc":
        counts["selectors"] += 1
        check(symbol.count(":") == len(args) - 1, f"-{symbol}: {len(args) - 1} arguments")
        if check(symbol in RECEIVER, f"-{symbol}: which class gets it? Add it to RECEIVER."): matches(f"-[{RECEIVER[symbol]} {symbol}]", args[1:], result, methods(RECEIVER[symbol], symbol))
    elif kind == "c_symbol":
        counts["callbacks"] += 1
        m = re.search(rf'@target\(os: "macos"\) @c_fn\("{symbol}"[^)]*\) pub fn (\w+)\(', whole)
        if check(m, f"{symbol}: no such callback"): check(re.search(rf"\.{m[1]}\(", keep), f"{m[1]} is not in keep_callbacks")
    else:
        counts["C functions"] += 1
        if symbol in OTHER: matches(symbol, args, result, [(OTHER[symbol][0].split(), OTHER[symbol][1], False)])
        else: matches(symbol, args, result, c_signatures(symbol))

for var in sorted(set(re.findall(r'(?:constant|address)\(c"(\w+)"\)', whole))):
    counts["variables"] += 1
    check(var in OTHER_VARIABLES or re.search(rf"\bstatic {var}:", rust), f"variable {var}: not found")
for name in sorted(set(re.findall(r'"(NSWorkspace\w+Notification)"', whole))):
    counts["variables"] += 1
    check(re.search(rf"\bstatic {name}:", rust), f"variable {name}: not found")
for mine, theirs in STRUCTS.items():
    counts["structs"] += 1
    body = re.search(rf"pub struct {mine} \{{(.*?)\}}", whole)[1]
    fields = [ours(f.split(":", 1)[1].split("=")[0]) for f in split(body)]
    want = re.search(rf"pub struct {theirs} \{{(.*?)\n\}}", rust, re.S)
    want = [machine(f.split(":", 1)[1]) for f in split(want[1])] if want else theirs.split()
    check(len(fields) == len(want) and all(same(a, b) for a, b in zip(fields, want)), f"struct {theirs}: {fields} against {want}")
def number(name):
    """The value of a constant, or None."""
    kind, _, member = name.rpartition(".")
    text = "\n".join(m[1] for m in re.finditer(rf"impl {kind}(?:: \w+)? \{{(.*?)\n\s{{0,4}}\}}", rust, re.S)) if kind else rust
    m = re.search(rf"\bconst {member}: \w+ = *\s*(?:\w+\()?([^;]+?)\)?;" if not kind else rf"\bconst {member}\b(?:: \w+)? = (?:Self\()?([^;]+?)\)?;", text)
    if not m: return None
    value = re.sub(r"(\w+)::(\w+)\.0", lambda n: str(number(f"{n[1]}.{n[2]}")), m[1])
    value = re.sub(r"(?<=[0-9a-fA-F])_?(?:u|i)(?:32|64|size)\b|\bas \w+", "", value).replace("!", "~")
    return eval(value, {"__builtins__": {}})

for text, name, value in NUMBERS:
    counts["numbers"] += 1
    check(text in whole, f"{name}: `{text}` is no longer in the source; correct NUMBERS")
    got = number(name)
    check(got == value, f"{name} is {got}, not {value}")

# What a Mac would refuse at the link, or what would be dead weight
listed = set(re.findall(r'"([^"]+)"', manifest.split("symbols: [", 1)[1].split("]", 1)[0].split("// The tests")[0]))
for s in sorted(used): check(s in listed or any(s.startswith(x[:-1]) for x in listed if x.endswith("*")), f"{s}: not in the symbols of package.blood")
for s in sorted(listed): check(s in used or s.endswith("*") and any(u.startswith(s[:-1]) for u in used), f"{s}: in the symbols of package.blood, but not used")

print(", ".join(f"{n} {what}" for what, n in counts.items()))
print(f"{len(OTHER) + len(OTHER_VARIABLES)} names are not in the crates; their signatures here come from the headers named in this file")
if bad: sys.exit("\n".join(bad))
print("all ok")
