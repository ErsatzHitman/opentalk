#!/usr/bin/env python3
"""Writes the small archives of the tests of `local`, always the same bytes:  python3 -I app/local/testdata/make.py

cases.json tells the tests what is in them."""
import bz2, gzip, hashlib, io, json, pathlib, random, tarfile, zipfile

here = pathlib.Path(__file__).resolve().parent
cases = {}


def write(name, data, **more):
    (here / name).write_bytes(data)
    cases[name] = {"sha256": hashlib.sha256(data).hexdigest(), "size": len(data), **more}


def noise(seed, n):
    return random.Random(seed).randbytes(n)


def entry(name, data=b"", kind=tarfile.REGTYPE, link=""):
    t = tarfile.TarInfo(name)
    t.size, t.type, t.linkname = (len(data) if kind == tarfile.REGTYPE else 0), kind, link
    return t, data


def tar(entries, fmt=tarfile.GNU_FORMAT):
    out = io.BytesIO()
    with tarfile.open(fileobj=out, mode="w", format=fmt) as t:
        for info, data in entries:
            t.addfile(info, io.BytesIO(data))
    return out.getvalue()


# --- a model as sherpa-onnx packs them: its folder, samples, and a network nobody needs
D = "sherpa-onnx-moonshine-test"
parts = {n: noise(n, 9000) for n in ["preprocess.onnx", "encode.int8.onnx", "uncached_decode.int8.onnx", "cached_decode.int8.onnx"]}
model = [entry(D + "/", kind=tarfile.DIRTYPE)]
model += [entry(f"{D}/{n}", d) for n, d in parts.items()]
model += [entry(f"{D}/tokens.txt", b"a 1\n"), entry(f"{D}/encode.onnx", noise("fp32", 3000)), entry(f"{D}/README.md", b"hello\n")]
model += [entry(f"{D}/test_wavs/", kind=tarfile.DIRTYPE), entry(f"{D}/test_wavs/0.wav", noise("wav", 4000))]
write("model.tar.bz2", bz2.compress(tar(model)))

# Takes a second or two to unpack, though it is small
slow = model[:-2] + [entry(f"{D}/again.bin", noise("again", 500) * 54_000)]
write("slow.tar.bz2", bz2.compress(tar(slow), 9))

# --- archives that want out, each behind files that are in order
small = [entry(f"{D}/{n}", noise(n, 300)) for n in parts] + [entry(f"{D}/tokens.txt", b"a 1\n")]
hostile = {
    "parent": [entry("../evil.txt", b"x")],
    "inner-parent": [entry(f"{D}/a/../../../evil.txt", b"x")],
    "absolute": [entry("/tmp/opentalk-evil.txt", b"x")],
    "backslash": [entry("..\\evil.txt", b"x")],
    "drive": [entry("C:evil.txt", b"x")],
    "symlink": [entry(D, kind=tarfile.SYMTYPE, link="/tmp"), entry(D + "/evil.txt", b"x")],
    "hardlink": [entry("passwd", kind=tarfile.LNKTYPE, link="/etc/passwd")],
    "fifo": [entry("pipe", kind=tarfile.FIFOTYPE)],
    "device": [entry("dev", kind=tarfile.CHRTYPE)],
    "twice": [entry("a.txt", b"1"), entry("a.txt", b"2")],
}
for name, entries in hostile.items():
    write(f"hostile-{name}.tar.bz2", bz2.compress(tar(small + entries)))
long = "/".join(["deep" * 10] * 4)
write("hostile-pax.tar.bz2", bz2.compress(tar(small + [entry("../" + long + "/evil.txt", b"x")], tarfile.PAX_FORMAT)))
whole = bz2.compress(tar(small))
write("hostile-cut.tar.bz2", whole[: len(whole) // 2])
bent = bytearray(whole)
bent[len(bent) // 2] ^= 0x10
write("hostile-bent.tar.bz2", bytes(bent))
write("hostile-cut-tar.tar.bz2", bz2.compress(tar(small)[:2_000]))
write("hostile-no-tar.tar.bz2", bz2.compress(b"hello " * 500))
write("hostile-no-bzip2.tar.bz2", b"PK\3\4" + bytes(200))
write("hostile-empty.tar.bz2", bz2.compress(tar([])))
write("hostile-other.tar.bz2", bz2.compress(tar([entry(f"{D}/tokens.txt", b"a 1\n")])))

# --- names that need a record of their own
names = [entry(long + "/file.txt", b"long"), entry("umlaut-\u00e4.txt", b"utf8")]
write("names-gnu.tar.bz2", bz2.compress(tar(names)), files={long + "/file.txt": "long", "umlaut-\u00e4.txt": "utf8"})
write("names-pax.tar.bz2", bz2.compress(tar(names, tarfile.PAX_FORMAT)), files={long + "/file.txt": "long", "umlaut-\u00e4.txt": "utf8"})
write("names-ustar.tar.bz2", bz2.compress(tar(names, tarfile.USTAR_FORMAT)), files={long + "/file.txt": "long", "umlaut-\u00e4.txt": "utf8"})

# --- bzip2 by itself: every kind of run, more than one stream, more than one block
text = " ".join(random.Random(1).choice(["the", "report", "of", "a", "day", "by", "end"]) for _ in range(60_000)).encode()
plain = {
    "runs": b"".join(bytes([i % 7]) * (i % 300) for i in range(3000)),
    "four": b"aaaa" * 3 + b"b" + b"aaaa",
    "one": b"x",
    "noise": noise("bz", 12_000),
    "text": text,
    "all": bytes(range(256)) * 40,
}
for name, data in plain.items():
    write(f"plain-{name}.bz2", bz2.compress(data, 1), plain_size=len(data), plain_sha256=hashlib.sha256(data).hexdigest())
two = bz2.compress(b"first ", 1) + bz2.compress(b"second", 9)
write("plain-two.bz2", two, plain_size=12, plain_sha256=hashlib.sha256(b"first second").hexdigest())

# --- packages of the engine: servers that are shell scripts
SERVER = """#!/bin/sh
# Stands in for a server of sherpa-onnx: says what the engine waits for, then waits itself.
for a in "$@"; do case "$a" in --port=*) port=${a#--port=} ;; esac; done
echo "ot-net: loopback only" >&2
echo "$0 $*" >&2
echo "Listening on: $port" >&2
exec sleep 60
"""
wheel = io.BytesIO()
with zipfile.ZipFile(wheel, "w") as z:
    for i, kind in enumerate(["offline", "online"]):
        info = zipfile.ZipInfo(f"sherpa_onnx_bin-1.13.8.data/data/bin/sherpa-onnx-{kind}-websocket-server")
        info.compress_type = [zipfile.ZIP_DEFLATED, zipfile.ZIP_STORED][i]
        z.writestr(info, SERVER)
    z.writestr(zipfile.ZipInfo("other.txt"), "not wanted")
write("engine.whl", wheel.getvalue())
onnx = noise("onnx", 20_000)
write("engine.tgz", gzip.compress(tar([entry("package/readme", b"x"), entry("package/libonnxruntime.so", onnx)]), mtime=0))

(here / "cases.json").write_text(json.dumps(cases, indent=1, ensure_ascii=False) + "\n")
