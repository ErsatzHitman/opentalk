"""Prints the packages in app/ whose Blood tests can run on a system, for `blood test`.

    python3 tools/ci/test_packages.py windows|macos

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
# Naming a package without tests makes Blood take the tests of everything that uses it
has_test = lambda p: any(re.search(r'^\s*test "', f.read_text(encoding="utf-8"), re.M) for f in (app / p).rglob("*.blood"))
print(*sorted(p for p in packages - foreign if has_test(p)))
