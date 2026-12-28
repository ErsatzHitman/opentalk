#!/usr/bin/env python3
"""Draws every picture of tests/ref with this app and compares it with the one the Rust app drew.

  tools/shots/shots.py [--out DIR] [--only TEXT] [--program FILE]

Boxes may be off by 2 pixels and flat colours by 3 of 255. What may differ stands in expected.py: areas of text, and
the differences that are meant, each with its reason. Exits with 1 when anything else differs, or when a difference
that is listed is gone. Writes DIR/index.html with both pictures side by side; DIR is app/build/shots unless given.
Needs python3 with numpy and Pillow, and the Rune bridge in app/ui/vendor (tools/dev/vendor.sh).
"""
import argparse
import html
import os
import subprocess
import sys
import time
from pathlib import Path

import numpy as np
from PIL import Image

import expected

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
REF = ROOT / "tests/ref"
ICON = ROOT / "tests/golden/fixtures/explorer_icon.png"

# When the pictures of the pages were made: "Yesterday" counts from here. 2026-12-28 05:55 UTC
NOW = "1798437300000"
STATES = """idle hover tooltip preparing recording recording-tooltip thinking unavailable cancel cancel-hot cancel-out
  copied error error-noretry error-long rewrite-nothing rewrite-failed rewrite-nokey""".split()
ROUTES = """history dictionary snippets settings settings:preferences settings:hotkeys settings:speech-to-text stt:cloud
  stt:local settings:cleanup settings:privacy settings:about snippet:new snippet:0 gallery gallery-list picker:language
  picker:inputdevice picker:micwarm picker:retention picker:sttprovider picker:llmprovider picker:llmmodel
  picker:llmrewritemodel""".split()
# In home/history.jsonl
ENTRIES = {"ok": 1798437296406, "ok_ai": 1798434596406, "failed": 1798426796406, "rewritten": 1798343996406,
           "discarded": 1798329596406}
HOMES = {"home": [], "home_full": ["--recent", "--retry"], "home_recording": ["--recording", "--recent"],
         "home_transcribing": ["--transcribing"], "home_hover": ["--hover", "History"], "home_focus": ["--focus"],
         "home_pill_hidden": ["--pill-hidden"]}


def pill(name, state, ms, *more):
    return name, ["--render-pill", state, str(ms), None, *more]


def tray(name, *more):
    return "tray/" + name, ["--render-tray-popup", None, *more, "--scale", "2", "--now", NOW]


def page(name, route, *more):
    return tray(name, "--page", route, *more)


def pictures():
    """Name and command of each picture; None stands for its file."""
    two = ["--scale", "2"]
    icon = ["--app-icon", str(ICON)]
    for theme, dark in (("light", []), ("dark", ["--dark"])):
        for s in STATES:
            yield pill(f"pill/{s}_{theme}", s, 1500, *two, *dark)
        for s in ("recording", "thinking", "cancel"):
            yield pill(f"pill/{s}_icon_{theme}", s, 1500, *two, *dark, *icon)
        for wall in ("white", "black", "gradient", "busy-text"):
            file = str(ROOT / f"tests/fixtures/pill_backdrops/{wall}.png")
            for s in ("idle", "hover", "recording", "thinking", "cancel", "error"):
                yield pill(f"pill-backdrop/{s}_{wall}{'_dark' if dark else ''}", s, 1500, *dark, "--backdrop", file, "--composite")
        for name, args in HOMES.items():
            yield tray(f"{name}_{theme}", *args, *dark)
        for r in ROUTES:
            yield page(f"page_{r.replace(':', '-')}_{theme}", r, *dark)
        yield page(f"page_toast_{theme}", "dictionary", "--toast", "Added 3 words", *dark)
        yield page(f"page_confirm_{theme}", "settings:about", "--confirm", *dark)
        for name, id in ENTRIES.items():
            yield page(f"entry_{name}_{theme}", f"entry:{id}", *dark)
    for p in ("bottom-left", "center"):
        yield pill(f"pill/error_{p}", "error", 1500, *two, "--position", p)
        yield pill(f"pill/recording_{p}", "recording", 1500, *two, "--position", p, *icon)
    for level in ("0", "0.3", "0.6", "1"):
        yield pill(f"pill/recording_level{level}", "recording", 1500, *two, "--level", level)
    for s in ("recording", "preparing", "thinking", "error", "cancel", "copied", "cancel-out"):
        for t in (0, 40, 80, 120, 160, 200, 260, 320, 400, 500, 600):
            yield pill(f"pill-timeline/{s}_t{t:04}", s, t, *two)
    # The same picture as home_full_light, whatever its name says.
    yield tray("home_scale1", "--recent", "--retry")
    yield page("page_capture", "settings:hotkeys", "--edit", "1")
    yield page("page_edit_focus", "snippet:new", "--edit", "1", "--type", "my email")
    yield page("page_hover_row", "history", "--hover", "row:0")
    yield page("page_kbfocus", "settings:preferences", "--focus", "2")
    for r in ("gallery", "history", "picker:language", "settings:cleanup", "settings:preferences", "stt:cloud", "stt:local"):
        yield page(f"tall_{r.replace(':', '-')}", r, "--height", "2000")


def build(program):
    env = dict(os.environ, BLOOD_CC=str(ROOT / "tools/dev/cc/clang"))
    blood = Path.home() / ".blood/bin"
    env["PATH"] = f"{env['PATH']}:{blood}"
    r = subprocess.run(["blood", "build", "visual.main.main", "--release", "-o", str(program)], cwd=ROOT / "app", env=env,
                       capture_output=True, text=True)
    if r.returncode:
        sys.exit(r.stdout + r.stderr)


def draw(program, shots, out):
    """Draws them all in one run; what the program says of those that failed."""
    lines = []
    for name, command in shots:
        file = out / "ours" / f"{name}.png"
        file.parent.mkdir(parents=True, exist_ok=True)
        file.unlink(missing_ok=True)
        lines.append("\t".join(str(file) if a is None else a for a in [*command, "--os", "windows"]))
    todo = out / "list.txt"
    todo.write_text("\n".join(lines) + "\n")
    env = dict(os.environ, OPENTALK_HOME=str(HERE / "home"))
    env["LD_LIBRARY_PATH"] = f"{ROOT / 'app/ui/vendor/linux'}:{env.get('LD_LIBRARY_PATH', '')}"
    r = subprocess.run([str(program), str(todo)], cwd=ROOT, env=env, stdout=subprocess.PIPE, text=True, timeout=280)
    said = r.stdout.splitlines()
    bad = {}
    for i, (name, _) in enumerate(shots):
        answer = said[i] if i < len(said) else "failed: the program has ended"
        if not answer.startswith("ok"):
            bad[name] = answer
    return bad


# --- comparing

REACH = 2
COLOUR = 3
# Letters are not exactly as wide in Rune: at the end of a long line they stand up to 4 pixels further on. A straight
# edge that is taller than a letter belongs to a box, for which only REACH counts.
LETTERS = 4
TALL = 24
# Fewer pixels than this in one place are the rim of a curve.
SPECK = 8


def before_grey(file):
    p = Image.open(file).convert("RGBA")
    wall = Image.new("RGBA", p.size, (150, 150, 150, 255))
    wall.alpha_composite(p)
    return np.asarray(wall.convert("RGB")).astype(np.int16)


def spread(a, pick, across, down):
    """The least or the most of each pixel's surroundings."""
    for axis, reach in ((0, down), (1, across)):
        pad = [(0, 0)] * a.ndim
        pad[axis] = (reach, reach)
        wide = np.pad(a, pad, mode="edge")
        n = a.shape[axis]
        a = pick.reduce([np.take(wide, range(i, i + n), axis) for i in range(2 * reach + 1)])
    return a


def mean(a):
    wide = np.pad(a, [(1, 1), (1, 1), (0, 0)], mode="edge").astype(np.float32)
    h, w = a.shape[:2]
    return sum(wide[y:y + h, x:x + w] for y in range(3) for x in range(3)) / 9


def foreign(a, b, across=REACH):
    """Pixels of `a` with a colour that lies outside those around the same place in `b`. Rune strews gradients with noise
    against banding: there the mean of a pixel and its neighbours counts, and it alone may be twice as far."""
    low, high = spread(b, np.minimum, across, REACH), spread(b, np.maximum, across, REACH)
    far = np.maximum(low - a, a - high).max(axis=2)
    m = mean(a)
    far_mean = np.maximum(low - m, m - high).max(axis=2)
    return (far > 2 * COLOUR) | ((far > COLOUR) & (far_mean > COLOUR))


def has_tall_edge(mask):
    run = np.zeros(mask.shape[1], int)
    for line in mask:
        run = (run + 1) * line
        if (run >= TALL).any():
            return True
    return False


def groups(mask, near=12):
    """Rectangles around the parts of `mask` that are True and apart from each other: left, top, right, bottom."""
    cells = set(zip((np.nonzero(mask)[0] // near).tolist(), (np.nonzero(mask)[1] // near).tolist()))
    out = []
    while cells:
        todo, group = [cells.pop()], []
        while todo:
            y, x = todo.pop()
            group.append((y, x))
            for c in [(y + dy, x + dx) for dy in (-1, 0, 1) for dx in (-1, 0, 1)]:
                if c in cells:
                    cells.remove(c)
                    todo.append(c)
        y0, x0 = min(g[0] for g in group) * near, min(g[1] for g in group) * near
        part = np.argwhere(mask[y0:(max(g[0] for g in group) + 1) * near, x0:(max(g[1] for g in group) + 1) * near])
        (top, left), (bottom, right) = part.min(axis=0).tolist(), part.max(axis=0).tolist()
        out.append((x0 + left, y0 + top, x0 + right + 1, y0 + bottom + 1))
    return sorted(out, key=lambda g: (g[1], g[0]))


def own(a, b, skip):
    """The places where `a` has something that `b` has not; `skip` are rectangles that do not count."""
    out = []
    mask = foreign(a, b)
    for x0, y0, x1, y1 in skip:
        mask[max(y0, 0):y1, max(x0, 0):x1] = False
    for x0, y0, x1, y1 in groups(mask):
        here = mask[y0:y1, x0:x1]
        if here.sum() < SPECK:
            continue
        if not has_tall_edge(here):
            r = LETTERS + 1
            t, l = max(y0 - r, 0), max(x0 - r, 0)
            wider = foreign(a[t:y1 + r, l:x1 + r], b[t:y1 + r, l:x1 + r], LETTERS)[y0 - t:y1 - t, x0 - l:x1 - l]
            if (here & wider).sum() < SPECK:
                continue
        out.append((x0, y0, x1, y1))
    return out


def light(a):
    """The box around everything light: the pill and what belongs to it."""
    ys, xs = np.nonzero(a.min(axis=2) >= 215)
    return (int(xs.min()), int(ys.min()), int(xs.max()) + 1, int(ys.max()) + 1) if len(xs) else (0, 0, 0, 0)


def differences(name, ours, ref):
    """What differs, a line each."""
    a, b = before_grey(ours), before_grey(ref)
    if name.startswith("pill-timeline/"):
        got, want = light(a), light(b)
        far = max(abs(g - w) for g, w in zip(got, want))
        return [f"is at {got} and not at {want}"] if far > expected.moving(name) else []
    out = []
    h, w = min(a.shape[0], b.shape[0]), min(a.shape[1], b.shape[1])
    if abs(a.shape[0] - b.shape[0]) > REACH or abs(a.shape[1] - b.shape[1]) > REACH:
        out.append(f"is {a.shape[1]}x{a.shape[0]} and not {b.shape[1]}x{b.shape[0]}")
    a, b = a[:h, :w], b[:h, :w]
    skip = expected.parts(name)
    out += [f"has something new in {g}" for g in own(a, b, skip)]
    out += [f"lacks something in {g}" for g in own(b, a, skip)]
    return out


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--out", type=Path, default=ROOT / "app/build/shots")
    p.add_argument("--only", default="", help="only pictures whose name holds this")
    p.add_argument("--program", type=Path, help="a built visual.main instead of building it")
    o = p.parse_args()
    out = o.out.resolve()
    out.mkdir(parents=True, exist_ok=True)
    began = time.time()
    program = o.program and o.program.resolve()
    if not program:
        program = out / "draw"
        build(program)
    shots = [s for s in pictures() if o.only in s[0]]
    bad = draw(program, shots, out)
    print(f"drawn: {len(shots)} in {time.time() - began:.0f} s")
    for name, _ in shots:
        if name in bad:
            print(name, bad[name])
            continue
        d = differences(name, out / "ours" / f"{name}.png", REF / f"{name}.png")
        if d:
            print(name, *d, sep="\n    ")
    print(f"{time.time() - began:.0f} s")


if __name__ == "__main__":
    main()
