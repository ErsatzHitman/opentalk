"""Prints the packages in app/ whose Blood tests can run on a system, for `blood test`.

    python3 tools/ci/test_packages.py windows|macos [drawing|rest]

`drawing`: only those with a test that has Rune draw pictures, which takes long on a machine without a graphics driver.
`rest`: the others.

On Linux tools/dev/check.sh runs all of them. Elsewhere the packages of the other systems are left out, because their
tests call C libraries which that system does not have, and one that does not link fails the whole run.
"""
import pathlib, re, sys

LINUX = "dbus linput linsys portal wl x11"
FOREIGN = {
    "windows": f"{LINUX} macin macsys objc seal",  # seal is libsodium, for macOS and Linux
    "macos": f"{LINUX} winput winsys",
}

app = pathlib.Path(__file__).resolve().parents[2] / "app"
packages = {p.parent.name for p in app.glob("*/package.blood")}
foreign = set(FOREIGN[sys.argv[1]].split())
if foreign - packages: sys.exit(f"no such package in app/: {' '.join(sorted(foreign - packages))}")
# `blood test NAME` takes the tests of NAME. Without a *_tests.blood file there it also takes those of every package
# that uses NAME, and with them the tests of other systems.
# The tests of a package inside another one's folder, as look/draw, come with those of the outer one.
tests, inline, drawing = set(), set(), set()
for p in packages - foreign:
    text = {f.name: f.read_text(encoding="utf-8") for f in (app / p).rglob("*.blood")}
    with_test = [name for name, t in text.items() if re.search(r'^\s*test "', t, re.M)]
    if with_test: tests.add(p)
    if with_test and any(".t_png(" in t for t in text.values()): drawing.add(p)
    if with_test and not any(name.endswith("_tests.blood") for name in with_test): inline.add(p)
if inline: sys.exit(f"these need a file *_tests.blood for their tests: {' '.join(sorted(inline))}")
print(*sorted({"drawing": drawing, "rest": tests - drawing}[sys.argv[2]] if sys.argv[2:] else tests))
