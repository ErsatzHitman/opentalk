"""Compares every macOS name this package uses with the bindings that objc2 generated from Apple's headers.

    python3 app/macin/check_names.py [CARGO_REGISTRY_SRC]

Blood sends a selector as it is written: a wrong one, or a wrong type, is only noticed when a Mac runs it.
So this checks, against the objc2 crates that cargo has downloaded (default: ~/.cargo/registry/src/*):

  C functions   exist, with the same number of arguments and the same machine type for each and the result
  classes       exist
  selectors     exist in the class that gets them, with the same machine types
  variables     exist (kCF..., NS..., kTIS...)
  structs       have the same fields in the same order, each of the same size
  numbers       event types and fields, tap places, enum values: as in Apple's headers

What objc2 does not have is in OTHER below, with where its signature comes from.
Needs no Mac and proves nothing about how macOS behaves.
"""
import collections, functools, pathlib, re, sys

here = pathlib.Path(__file__).resolve().parent
given = sys.argv[1:] or [str(p) for p in (pathlib.Path.home() / ".cargo/registry/src").glob("*")]
crates = [p for root in given for p in pathlib.Path(root).glob("*") if re.match(r"(objc2|dispatch2|block2|libc-0)", p.name)]
if not any(p.name.startswith("objc2-app-kit") for p in crates): sys.exit("no objc2 crates found; run `cargo fetch` in a project that uses them")
rust = "\n".join(f.read_text("utf-8", "replace") for p in crates if not p.name.startswith("libc-") for f in sorted((p / "src").rglob("*.rs")))
rust = re.sub(r"(?m)^\s*//.*$", "", rust)
libc = "\n".join(f.read_text("utf-8", "replace") for p in crates if p.name.startswith("libc-") for f in sorted((p / "src").rglob("*.rs")) if "apple" in f.parts or f.parent.name == "unix")
blood = {f.name: f.read_text("utf-8") for f in sorted(here.glob("*.blood")) if not f.name.endswith("_tests.blood")}
whole = "\n".join(blood.values())

# Name: (argument types, result, source). "p" = 64 bits, "i64/32/16/8" = integers, "f64/f32", "" = none.
OTHER = {
    "TISCopyCurrentKeyboardLayoutInputSource": ("", "p", "HIToolbox/TextInputSources.h"),
    "TISCopyCurrentASCIICapableKeyboardLayoutInputSource": ("", "p", "HIToolbox/TextInputSources.h"),
    "TISCopyCurrentKeyboardInputSource": ("", "p", "HIToolbox/TextInputSources.h"),
    "TISGetInputSourceProperty": ("p p", "p", "HIToolbox/TextInputSources.h"),
    "LMGetKbdType": ("", "i8", "CarbonCore/LowMem.h"),
    "UCKeyTranslate": ("p i16 i16 i32 i32 i32 p i64 p p", "i32", "CarbonCore/UnicodeUtilities.h"),
    "IsSecureEventInputEnabled": ("", "i8", "HIToolbox/CarbonEventsCore.h"),
    "notify_register_mach_port": ("p p i32 p", "i32", "notify.h"),
    "notify_cancel": ("i32", "i32", "notify.h"),
    "objc_autoreleasePoolPush": ("", "p", "the Objective-C runtime's ABI (clang: AutomaticReferenceCounting)"),
    "objc_autoreleasePoolPop": ("p", "", "the Objective-C runtime's ABI (clang: AutomaticReferenceCounting)"),
}
OTHER_VARIABLES = {
    "kTISPropertyUnicodeKeyLayoutData": "HIToolbox/TextInputSources.h", "kTISPropertyInputSourceType": "HIToolbox/TextInputSources.h",
    "kTISTypeKeyboardLayout": "HIToolbox/TextInputSources.h",
}
# Who gets each selector. The first class that has the method counts, so list the class before its parents.
RECEIVER = {
    "NSString": "initWithBytes:length:encoding: UTF8String lengthOfBytesUsingEncoding:",
    "NSData": "dataWithBytes:length: length getBytes:length:",
    "NSMutableArray NSArray": "array addObject: count objectAtIndex:",
    "NSDictionary": "dictionaryWithObject:forKey: objectForKey:",
    "NSNumber": "intValue",
    "NSPasteboard": "generalPasteboard changeCount accessBehavior pasteboardItems stringForType: clearContents prepareForNewContentsWithOptions: writeObjects:",
    "NSPasteboardItem": "types dataForType: setData:forType: setString:forType: setDataProvider:forTypes:",
    "NSWorkspace": "sharedWorkspace notificationCenter frontmostApplication openApplicationAtURL:configuration:completionHandler:",
    "NSWorkspaceOpenConfiguration": "configuration setActivates: setAddsToRecentItems:",
    "NSNotificationCenter": "addObserver:selector:name:object: removeObserver:",
    "NSNotification": "userInfo",
    "NSRunningApplication": "processIdentifier bundleIdentifier bundleURL executableURL localizedName runningApplicationWithProcessIdentifier: activateWithOptions: isTerminated isHidden unhide",
    "NSURL": "path",
    "NSApplication": "sharedApplication yieldActivationToApplication: isActive keyWindow",
    "NSWindow": "orderOut:",
    "NSPasteboardItemDataProvider": "pasteboard:item:provideDataForType:",
}
RECEIVER = {sel: classes.split() for classes, sels in RECEIVER.items() for sel in sels.split()}
# Of NSObject itself, which objc2 writes by hand.
ROOT = {"alloc": ("", "p"), "new": ("", "p"), "autorelease": ("", "p"), "respondsToSelector:": ("p", "i8")}
# Ours, not Apple's.
OURS = {"appActivated:"}
# (as in our source, objc2's type, member, value)
NUMBERS = [
    ("priv const KEY_DOWN: u32 = 10", "CGEventType", "KeyDown", 10), ("priv const KEY_UP: u32 = 11", "CGEventType", "KeyUp", 11),
    ("priv const FLAGS_CHANGED: u32 = 12", "CGEventType", "FlagsChanged", 12),
    ("ty >= 0xFFFFFFFE", "CGEventType", "TapDisabledByTimeout", 0xFFFFFFFE), ("ty >= 0xFFFFFFFE", "CGEventType", "TapDisabledByUserInput", 0xFFFFFFFF),
    ("priv const REPEAT: u32 = 8", "CGEventField", "KeyboardEventAutorepeat", 8), ("priv const KEYCODE: u32 = 9", "CGEventField", "KeyboardEventKeycode", 9),
    ("priv const FROM_PID: u32 = 41", "CGEventField", "EventSourceUnixProcessID", 41), ("priv const USER_DATA: u32 = 42", "CGEventField", "EventSourceUserData", 42),
    ("priv const SESSION: i32 = 0", "CGEventSourceStateID", "CombinedSessionState", 0), ("Os.source_flags(1)", "CGEventSourceStateID", "HIDSystemState", 1),
    ("Os.new_source(-1)", "CGEventSourceStateID", "Private", -1),
    ("Os.tap_create(1, 0, 0,", "CGEventTapLocation", "SessionEventTap", 1), ("Os.tap_create(1, 0, 0,", "CGEventTapPlacement", "HeadInsertEventTap", 0),
    ("Os.tap_create(1, 1, 0,", "CGEventTapPlacement", "TailAppendEventTap", 1), ("Os.tap_create(1, 0, 0,", "CGEventTapOptions", "Default", 0),
    ("Os.post(1,", "CGEventTapLocation", "SessionEventTap", 1),
    ("priv const NO_ANSWER: i32 = -25204", "AXError", "CannotComplete", -25204),
    ("behavior != 1", "NSPasteboardAccessBehavior", "Ask", 1), ("behavior != 3", "NSPasteboardAccessBehavior", "AlwaysDeny", 3),
    ("Os.prepare(pb, 1)", "NSPasteboardContentsOptions", "CurrentHostOnly", 1),
    ("Os.run_mode(mode, seconds, true) == 1", "CFRunLoopRunResult", "Finished", 1),
    ("priv const CMD: u64 = 0x100008", "CGEventFlags", "MaskCommand", 0x100000),
    ("0x9E0000", "CGEventFlags", "MaskCommand|MaskShift|MaskControl|MaskAlternate|MaskSecondaryFn", 0x9E0000),
]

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


KNOWN = {"i8": "i8", "u8": "i8", "bool": "i8", "Bool": "i8", "Boolean": "i8", "i16": "i16", "u16": "i16", "u32": "i32", "i32": "i32", "c_int": "i32", "c_uint": "i32",
         "i64": "i64", "u64": "i64", "isize": "i64", "usize": "i64", "NSInteger": "i64", "NSUInteger": "i64", "c_long": "i64", "c_ulong": "i64", "f32": "f32", "c_float": "f32",
         "f64": "f64", "c_double": "f64", "CGFloat": "f64", "()": "", "Sel": "p", "Imp": "p", "pid_t": "i32", "mach_port_t": "i32", "size_t": "i64", "useconds_t": "i32",
         "dispatch_function_t": "p", "qos_class_t": "i32", "UniCharCount": "i64"}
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
    if t in ALIAS: return machine(ALIAS[t])
    return f"unknown:{t}"

OUR_TYPES = {"u8": "i8", "bool": "i8", "u16": "i16", "u32": "i32", "i32": "i32", "u64": "i64", "i64": "i64", "f32": "f32", "f64": "f64", "Obj": "i64", "Cls": "i64", "Sel": "i64", "()": ""}
def ours(t, convention=""):
    t = t.strip()
    if "@ptr" in convention or "mut" in convention.split() or t in ("SourceContext", "PortContext"): return "i64"
    m = re.match(r"Option<(.*)>$", t)
    if m: return ours(m[1])
    if t.startswith("std.ffi."): return "i64"
    return OUR_TYPES.get(t, f"unknown:{t}")
def same(a, b): return a.replace("p", "i64") == b.replace("p", "i64")


def our_functions():
    """(attribute, symbol, name, argument types, result) of every function of `Os`."""
    body = blood["sys.blood"].split("pub shareable extern service Os {", 1)[1].split("\n}\n", 1)[0]
    for line in body.splitlines():
        line = line.strip()
        m = re.match(r'(?:@(\w+)\("([^"]+)"\) )?fn (\w+)\(', line)
        if not m:
            check(not line or line.startswith("//"), f"not understood: {line}")
            continue
        end = closing(line, m.end(), "(", ")")
        rest = re.match(r'(?: -> (.+?))?(?: = "([^"]+)")?$', line[end:])
        types = []
        for a in split(line[m.end():end - 1]):
            left, t = a.rsplit(":", 1) if ": [" not in a else a.split(":", 1)
            types.append(ours(t, left))
        yield m[1], m[2] or rest[2], m[3], types, ours(rest[1]) if rest[1] else ""


def index(pattern, text):
    """{name: matches} for a pattern whose first group that holds something is the name."""
    out = collections.defaultdict(list)
    for m in re.finditer(pattern, text): out[next(filter(None, m.groups()))].append(m)
    return out

FUNCTIONS = [(text, index(r"\bfn (\w+)\s*\(", text)) for text in (rust, libc)]
def c_signatures(name):
    for text, places in FUNCTIONS:
        for m in places[name]:
            i = closing(text, m.end(), "(", ")")
            args = [machine(a.split(":", 1)[1]) for a in split(text[m.end():i - 1]) if ":" in a]
            r = re.match(r"\s*->\s*([^;{]+)[;{]", text[i:])
            yield args, machine(r[1]) if r else ""


BLOCKS = index(r"(?m)^ *(?:impl(?:<[^{\n]*?>)? (\w+)(?:<[^{\n]*?>)?|pub unsafe trait (\w+)[^{\n]*) \{", rust)
def methods(cls, sel):
    """The signatures of `sel` in the impl blocks of a class, or in a protocol."""
    for b in BLOCKS[cls]:
        block = rust[b.end():closing(rust, b.end(), "{", "}")]
        for m in re.finditer(rf"method\({re.escape(sel)}\)\)\]", block):
            f = re.search(r"\bfn \w+(?:<[^(]*>)?\s*\(", block[m.end():])
            start = m.end() + f.end()
            j = closing(block, start, "(", ")")
            args = [a for a in split(block[start:j - 1]) if not re.match(r"&?(mut )?self$|this: Allocated|_?mtm\b", a)]
            r = re.match(r"\s*->\s*([^;{]+?)\s*(?:where[^;{]*)?[;{]", block[j:])
            yield [machine(a.split(":", 1)[1]) for a in args], machine(r[1]) if r else ""


counts = dict.fromkeys(("C functions", "selectors", "classes", "variables", "structs", "numbers"), 0)
def matches(what, args, result, candidates):
    candidates = list(candidates)
    if not check(candidates, f"{what}: not found"): return
    fits = any(len(a) == len(args) and all(same(x, y) for x, y in zip(a, args)) and same(r, result) for a, r in candidates)
    check(fits, f"{what}: we have ({' '.join(args)}) -> {result or 'nothing'}, Apple has " + " or ".join(sorted({f"({' '.join(a)}) -> {r or 'nothing'}" for a, r in candidates})))

used_selectors = set()
for kind, symbol, name, args, result in our_functions():
    if kind == "objc_class":
        counts["classes"] += 1
        check(re.search(rf"pub struct {symbol}\b", rust), f"class {symbol}: not found")
    elif kind == "objc":
        counts["selectors"] += 1
        used_selectors.add(symbol)
        check(symbol.count(":") == len(args) - 1, f"-{symbol}: {len(args) - 1} arguments")
        if symbol in ROOT: matches(f"-{symbol}", args[1:], result, [([x for x in ROOT[symbol][0].split()], ROOT[symbol][1])])
        elif check(symbol in RECEIVER, f"-{symbol}: which class gets it? Add it to RECEIVER."):
            matches(f"-[{RECEIVER[symbol][0]} {symbol}]", args[1:], result, (s for c in RECEIVER[symbol] for s in methods(c, symbol)))
    elif kind == "c_symbol" and symbol.startswith("otk_"):
        check(re.search(rf'@target\(os: "macos"\) @c_fn\("{symbol}"\)', whole), f"{symbol}: no such callback")
        check(re.search(rf"^pub fn keep_callbacks.*?^}}", whole, re.S | re.M), "keep_callbacks is gone")
    elif kind == "c_symbol": check(re.search(rf"pub static {symbol}:", rust), f"{symbol}: not found"); counts["variables"] += 1
    else:
        counts["C functions"] += 1
        # The caller of objc_getClass and the like sees only the address.
        if symbol in OTHER: matches(symbol, args, result, [(OTHER[symbol][0].split(), OTHER[symbol][1])])
        else: matches(symbol, args, result, c_signatures(symbol))

# Names in the code itself
for sel in set(re.findall(r'Os\.sel\(c"([^"]+)"\)', whole)):
    if sel in OURS: continue
    counts["selectors"] += 1
    check(sel in used_selectors or any(True for c in RECEIVER.get(sel, []) for _ in methods(c, sel)), f"-{sel}: not found")
callbacks = {"provide_text": "pasteboard:item:provideDataForType:"}
for name, sel in callbacks.items():
    m = re.search(rf"pub fn {name}\(([^)]*)\)", whole)
    args = [ours(a.split(":", 1)[1]) for a in split(m[1])][2:]
    matches(f"our {sel}", args, "", methods(RECEIVER[sel][0], sel))
for protocol in set(re.findall(r'Os\.protocol_named\(c"(\w+)"\)', whole)): check(re.search(rf"pub unsafe trait {protocol}\b", rust), f"protocol {protocol}: not found")
for var in set(re.findall(r'constant\(c"(\w+)"\)', whole)):
    counts["variables"] += 1
    check(var in OTHER_VARIABLES or re.search(rf"\bstatic {var}:", rust), f"variable {var}: not found")
for mine, theirs in (("SourceContext", "CFRunLoopSourceContext"), ("PortContext", "CFMachPortContext")):
    counts["structs"] += 1
    body = re.search(rf"priv struct {mine} \{{(.*?)\}}", blood["sys.blood"], re.S)[1]
    fields = [ours(t) for t in re.findall(r"\w+: ([\w.]+(?:<.*>)?)", body)]
    want = re.search(rf"pub struct {theirs} \{{(.*?)\n\}}", rust, re.S)[1]
    want = [machine(f.split(":", 1)[1]) for f in split(want)]
    check(len(fields) == len(want) and all(same(a, b) for a, b in zip(fields, want)), f"struct {theirs}: {fields} against {want}")
for text, kind, members, value in NUMBERS:
    counts["numbers"] += 1
    check(text in whole, f"{kind}.{members}: `{text}` is no longer in the source; correct NUMBERS")
    got = 0
    for member in members.split("|"):
        m = re.search(rf"impl {kind} \{{(.*?)\n\}}", rust, re.S) or re.search(rf"impl {kind}: \w+ \{{(.*?)\n\s*\}}", rust, re.S)
        m = m and re.search(rf"\bconst {member}\b(?:: Self)? = (?:Self\()?([^;]+?)\)?;", m[1])
        if not check(m, f"{kind}.{member}: not found"): break
        got |= eval(re.sub(r"(?<=[0-9a-fA-F])_?(?:u|i)(?:32|64|size)\b|\bas \w+", "", m[1]), {"__builtins__": {}})
    else: check(got & 0xFFFFFFFFFFFFFFFF == value & 0xFFFFFFFFFFFFFFFF, f"{kind}.{members} is {got:#x}, not {value:#x}")
# What a Mac would refuse at the link, or what would be dead weight
manifest = (here / "package.blood").read_text("utf-8")
used = {s for _, s, *_ in our_functions()} | set(re.findall(r'Os\.sel\(c"([^"]+)"\)', whole))
listed = set(re.findall(r'"([^"]+)"', manifest.split("symbols: [", 1)[1].split("]", 1)[0]))
globs = [x[:-1] for x in listed if x.endswith("*")]
for s in sorted(used):
    check(s in listed or any(s.startswith(g) for g in globs), f"{s}: not in the symbols of package.blood")
for s in sorted(listed - used): check(s.endswith("*"), f"{s}: in the symbols of package.blood, but not used")
for op in re.findall(r"(?m)^\s*(?:@\w+\(\"[^\"]+\"\) )?fn (\w+)\(", blood["sys.blood"].split("pub shareable extern service Os {", 1)[1].split("\n}\n", 1)[0]):
    check(re.search(rf"\bOs\.{op}\(", whole), f"Os.{op} is not used")

print(", ".join(f"{n} {what}" for what, n in counts.items()), "compared with", ", ".join(sorted(p.name for p in crates if p.name.startswith(("objc2-app", "objc2-core-g", "objc2-core-f", "objc2-found")))))
print(f"{len(OTHER) + len(OTHER_VARIABLES)} names are not in objc2; their signatures here come from the headers named in this file")
if bad: sys.exit("\n".join(bad))
print("all ok")
