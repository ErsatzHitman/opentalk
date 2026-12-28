"""Writes the grants every Dep needs: `allow_ffi: true` when the package leads to C code, `caps` when
it leads to a package that declares capabilities. Run after changing `deps`:  python3 tools/dev/grants.py app
"""
import pathlib, re, sys

root = pathlib.Path(sys.argv[1] if len(sys.argv) > 1 else ".")
text = {f.parent.name: f.read_text() for f in root.glob("*/package.blood")}
# What only the tests of a package use is no business of the packages above it.
used = {n: re.sub(r"^    test_deps: \[.*?^    \]", "", t, flags=re.M | re.S) for n, t in text.items()}
deps = {n: set(re.findall(r'Dep \{ name: "(\w+)"', t)) for n, t in used.items()}
ffi = {n for n, t in text.items() if "ffi: Ffi" in t}
caps = {}
for n, t in text.items():
    m = re.search(r"^    caps: \[(.*?)\]", t, re.M)
    caps[n] = set(re.findall(r"\.\w+", m.group(1))) if m else set()
changed = True
while changed:
    changed = False
    for n in text:
        c = caps[n].union(*(caps[d] for d in deps[n]))
        if c != caps[n]: caps[n] = c; changed = True
        if n not in ffi and deps[n] & ffi: ffi.add(n); changed = True
for n, t in text.items():
    def one(m):
        d = m.group(1)
        c = f', caps: [{", ".join(sorted(caps[d]))}]' if caps.get(d) else ""
        return f'Dep {{ name: "{d}"{c}{", allow_ffi: true" if d in ffi else ""} }}'
    new = re.sub(r'Dep \{ name: "(\w+)"[^}]*\}', one, t)
    if new != t: (root / n / "package.blood").write_text(new); print("fixed", n)
