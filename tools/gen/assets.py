"""Writes the icons, the app icon, the sample sound and the licences into app/assets/*_gen.blood as constants.

    python3 tools/gen/assets.py            writes the files
    python3 tools/gen/assets.py --check    writes nothing; ends with 1 when a file is not what it would write

Sources: tests/ref/icons/*.svg, or the file of the same name in app/assets/src/, which goes first;
assets/opentalk.ico; tests/fixtures/tts_clean.wav; THIRD_PARTY_NOTICES.md.
"""
import pathlib, struct, sys, xml.etree.ElementTree, zlib

root = pathlib.Path(__file__).resolve().parents[2]
out = root / "app/assets"

# In the order of the icons in the Rust app, whose names these are. The place in this list, from 1, is the number
# under which Rune knows the icon.
ICONS = """Mic Stop History Book Gear Pill Retry Power Copy Search Pencil Trash Play Sliders Keyboard Sparkle Shield Info
Check Close Link Download Plus ChevronRight ChevronLeft Logo""".split()
SIZES = (16, 32, 64, 128, 256)
LIMIT = 1024 * 1024  # bytes that Blood takes in one constant


def fits(name, data):
    if len(data) > LIMIT: sys.exit(f"{name} has {len(data)} bytes; one constant holds {LIMIT}")
    return data


def text_const(doc, name, text):
    data = fits(name, text.encode())
    escaped = text.replace("\\", "\\\\").replace('"', '\\"').replace("$", "$$").replace("\n", "\\n")
    if any(ord(c) < 32 for c in escaped): sys.exit(f"{name} holds a control character")
    return f'/// {doc}\npriv const {name}: str = "{escaped}" // {len(data)} bytes\n'


def bytes_const(doc, name, data):
    plain = {c: chr(c) for c in range(32, 127)} | {0x22: '\\"', 0x5C: "\\\\"}
    body = "".join(plain.get(c) or f"\\x{c:02x}" for c in fits(name, data))
    return f'/// {doc}\npriv const {name}: [u8; {len(data)}] = b"{body}"\n'


def svg(name):
    file = "".join("-" + c.lower() if c.isupper() else c for c in name)[1:] + ".svg"
    path = next(p for p in (out / "src" / file, root / "tests/ref/icons" / file) if p.exists())
    # The black is for viewers that know no colour of their own; in the app it would win over the tree's colour
    text = path.read_text("utf-8").strip().replace(' color="#000"', "", 1)
    node = xml.etree.ElementTree.fromstring(text)
    colours = {v for e in node.iter() for k, v in e.attrib.items() if k in ("fill", "stroke", "color", "style")}
    if "viewBox" not in node.attrib or "\n" in text or not {"currentColor"} <= colours <= {"currentColor", "none"}:
        sys.exit(f"{path}: wants one line, a viewBox and no colour but currentColor")
    return text


def icons():
    numbered = list(enumerate(ICONS, 1))
    lines = ["    " + ", ".join(ICONS[i:i + 9]) for i in range(0, len(ICONS), 9)]
    yield "@derive(Copy, Eq, Show)\npub enum Icon {\n" + "\n".join(lines) + "\n}\n"
    yield "/// Every icon, in the order of the numbers.\n"
    yield "pub fn icons() -> Vec<Icon> {\n    [\n" + "\n".join(
        "        " + " ".join(f".{n}," for n in ICONS[i:i + 9]) for i in range(0, len(ICONS), 9)) + "\n    ]\n}\n"
    yield "/// The number under which the app tells Rune about it; never 0.\n"
    yield "pub fn Icon.number(i: Icon) -> u32 {\n    match i {\n" + "\n".join(
        "        " + " ".join(f".{n} => {k}," for k, n in numbered[i:i + 5]) for i in range(0, len(ICONS), 5)) + "\n    }\n}\n"
    yield "/// A whole SVG that takes its colour from the tree (`currentColor`).\n"
    yield "pub fn Icon.svg(i: Icon) -> str {\n    match i {\n" + "".join(
        f'        .{n} => r#"{svg(n)}"#,\n' for n in ICONS) + "    }\n}\n"


def png_pixels(png):
    """(size, straight RGBA) of a square PNG with 8 bits a channel, as tools/make_icon.rs writes them."""
    if png[:8] != b"\x89PNG\r\n\x1a\n": sys.exit("the icon holds a picture that is not a PNG")
    at, packed, size = 8, b"", 0
    while at < len(png):
        n, kind = struct.unpack_from(">I4s", png, at)
        body = png[at + 8:at + 8 + n]
        at += n + 12
        if kind == b"IHDR":
            size, height, *form = struct.unpack(">IIBBBBB", body)
            if height != size or form != [8, 6, 0, 0, 0]: sys.exit(f"the icon holds a PNG of an unexpected form: {size}x{height} {form}")
        elif kind == b"IDAT": packed += body
    raw, line, above, pixels = zlib.decompress(packed), size * 4, bytearray(size * 4), bytearray()
    for y in range(size):
        start = y * (line + 1)
        way, row = raw[start], bytearray(raw[start + 1:start + 1 + line])
        for x in range(line):
            left, up, corner = (row[x - 4], above[x], above[x - 4]) if x >= 4 else (0, above[x], 0)
            if way == 4:  # Paeth: the neighbour nearest to left + up - corner
                guess = left + up - corner
                add = min((abs(guess - left), 0, left), (abs(guess - up), 1, up), (abs(guess - corner), 2, corner))[2]
            else: add = (0, left, up, (left + up) // 2)[way]
            row[x] = (row[x] + add) & 255
        pixels += row
        above = row
    return size, bytes(pixels)


def app_icon():
    ico = (root / "assets/opentalk.ico").read_bytes()
    pictures = {}
    for k in range(struct.unpack_from("<H", ico, 4)[0]):
        length, start = struct.unpack_from("<II", ico, 6 + 16 * k + 8)
        size, pixels = png_pixels(ico[start:start + length])
        pictures[size] = pixels
    for n in SIZES: yield bytes_const(f"{n} x {n} pixels.", f"APP_ICON_{n}", pictures[n])
    yield "/// The app icon, `size` pixels square, RGBA with straight alpha; empty for a size other than\n"
    yield f"/// {', '.join(map(str, SIZES))}.\npub fn app_icon(size: u32) -> Vec<u8> {{\n    match size {{\n" + "".join(
        f"        {n} => APP_ICON_{n}.to_vec(),\n" for n in SIZES) + "        _ => [],\n    }\n}\n"


def sample():
    wav = (root / "tests/fixtures/tts_clean.wav").read_bytes()
    yield bytes_const("Spoken by a machine.", "SAMPLE_WAV", wav)
    yield '/// What the "Test" buttons send: "Hey, can you send the quarterly report to Priya by end of day? Thanks."\n'
    yield "/// A WAV file, 16 kHz, mono, 16 bits.\npub fn sample_wav() -> Vec<u8> { SAMPLE_WAV.to_vec() }\n"


def licences():
    yield text_const("THIRD_PARTY_NOTICES.md.", "LICENCES", (root / "THIRD_PARTY_NOTICES.md").read_text("utf-8"))
    yield "/// The notices of everything the app is made of, as Markdown, for `--licenses` and the About page.\n"
    yield "pub fn licences() -> str { LICENCES }\n"


def escapes():
    """A test that the compiled constants are what was put in, for the characters the sources may hold one day."""
    text, data = 'a$b ${c} $(d) $$ {e} \\n "f" \\ \u00e9\u2026\U0001f399 #\n', bytes(range(256)) + b'\x00a $x ${y} \\x41 "'
    yield text_const("Characters that mean something in a string.", "TEXT", text)
    yield bytes_const("Every byte, and some that mean something in a string.", "BYTES", data)
    yield 'test "text and bytes come out of the generator as they went in" {\n'
    for name, want in (("std.bytes.of_str(TEXT)", text.encode()), ("BYTES.to_vec()", data)):
        yield f"    assert {name} == [{', '.join(map(str, want))}]\n"
    yield "}\n"


def main():
    if sys.argv[1:] not in ([], ["--check"]): sys.exit(__doc__)
    head = "// Generated by tools/gen/assets.py; do not edit.\n"
    files = {
        "icons_gen.blood": (head + "/// The icons, the sample sound, the app icon and the licences, all as constants.\nnamespace assets\n\n", icons),
        "app_icon_gen.blood": (head + "namespace assets\n\n", app_icon),
        "sample_gen.blood": (head + "namespace assets\n\n", sample),
        "licences_gen.blood": (head + "namespace assets\n\n", licences),
        "escapes_gen_tests.blood": (head + "namespace assets\n\n", escapes),
    }
    wrong = sorted({p.name for p in out.glob("*_gen*.blood")} - set(files))
    for name, (start, parts) in files.items():
        data = (start + "".join(parts())).encode()
        path = out / name
        if path.exists() and path.read_bytes() == data: continue
        if sys.argv[1:]: wrong.append(name)
        else:
            path.write_bytes(data)
            print(f"{path.relative_to(root)}: {len(data)} bytes")
    if wrong: sys.exit("not what tools/gen/assets.py writes: " + ", ".join(wrong))


main()
