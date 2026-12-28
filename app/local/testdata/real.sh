#!/bin/bash
# Installs the real engine and two small models from a mirror on this computer, dictates with them and looks at what
# the server does. For Linux.
#
#   app/local/testdata/real.sh WORK_DIR
#
# WORK_DIR/mirror is filled from the usual hosts first (250 MB); WORK_DIR needs 1 GB. PORT is that of the mirror. As
# root it also fills a small disk; with Wine and MinGW it starts the servers for Windows too.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd); repo=$(cd "$here/../../.." && pwd)
mkdir -p "$1/mirror" "$1/logs"; W=$(cd "$1" && pwd); PORT=${PORT:-18431}
wav="$repo/tests/fixtures/tts_clean.wav"
STREAM=sherpa-onnx-nemo-streaming-fast-conformer-transducer-en-480ms-int8
RELEASE=https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models
pids=(); tiny=
stop() { for p in "${pids[@]}"; do kill "$p" 2>/dev/null || true; done; if [ -n "$tiny" ]; then umount "$tiny" || true; fi; }
trap stop EXIT
fail() { echo "FAILED: $*" >&2; exit 1; }
has() { grep -qF -- "$2" "$1" || { cat "$1" >&2; fail "no '$2' in $1"; }; }
fetch() { [ -s "$W/mirror/${1##*/}" ] || curl -fsSL --retry 3 -o "$W/mirror/${1##*/}" "$1"; }

arch=$(uname -m)
for u in $(grep -o 'wheel("[^"]*manylinux2014_'"$arch"'.whl' "$repo/app/local/runtime.blood" | cut -d'"' -f2); do fetch "https://files.pythonhosted.org/packages/$u"; done
fetch "$RELEASE/sherpa-onnx-moonshine-tiny-en-int8.tar.bz2"; fetch "$RELEASE/$STREAM.tar.bz2"

(cd "$repo/app" && blood build local.main -o "$W/drive" >"$W/logs/build" 2>&1) || { cat "$W/logs/build"; exit 1; }
"$repo/tools/loopback/build.sh" "$W/lib" >/dev/null
serve() { python3 -I -m http.server "$2" --bind 127.0.0.1 --directory "$1" >"$W/logs/http.$2" 2>&1 & pids+=($!); sleep 1; }
serve "$W/mirror" "$PORT"
export OPENTALK_LOOPBACK="$W/lib/ot-net.so" OPENTALK_LOCAL_MIRROR="http://127.0.0.1:$PORT/"
drive() { "$W/drive" --with-test-model "$@"; }
# The folder has blanks, a colon and letters that are not ASCII, like the home of some users
root="$W/a b:ü/local"; rm -rf "$root"; mkdir -p "$root"

echo "1. install, transcribe, stream"
drive "$root" "install moonshine-tiny" "install test-streaming" wait "transcribe moonshine-tiny $wav" "transcribe moonshine-tiny $wav" "stream test-streaming $wav" "transcribe test-streaming $wav" show >"$W/logs/1"
grep -F "heard:" "$W/logs/1"
[ "$(grep -ciE 'heard:.*quarterly report.*end of day' "$W/logs/1")" = 4 ] || { cat "$W/logs/1"; fail "wrong words"; }
[ -z "$(ls -A "$root/work")" ] || fail "something is left in work/"
! grep -rqi quarterly "$root" --include=*.log --include=log.txt || fail "what was said is in a log"
[ ! -e "$root/models/moonshine-tiny/test_wavs" ] || fail "samples were unpacked"

echo "2. the server listens on 127.0.0.1 only, and is gone after OpenTalk was killed"
"$W/drive" "$root" "warm moonshine-tiny" "sleep 60000" >"$W/logs/2" & app=$!; pids+=("$app")
for _ in $(seq 100); do sleep 0.2; grep -q "Listening on" "$root/server.log" 2>/dev/null && break; done
server=$(pgrep -P "$app" -f websocket-server) || fail "no server"
ss -Htlnp | grep "pid=$server," | tee "$W/logs/ss"
grep -q " 127.0.0.1:" "$W/logs/ss" && ! grep -vq " 127.0.0.1:" "$W/logs/ss" || fail "it listens elsewhere"
kill -9 "$app"; wait "$app" 2>/dev/null || true
for _ in $(seq 20); do sleep 0.1; kill -0 "$server" 2>/dev/null || break; done
! kill -0 "$server" 2>/dev/null || fail "the server outlived OpenTalk"

echo "3. an engine without its library, and another file under the name of a model"
rm "$root"/runtime-*/ot-net.so
OPENTALK_LOOPBACK=/nowhere drive "$root" "transcribe moonshine-tiny $wav" >"$W/logs/3" || true
has "$W/logs/3" "The local engine could not be secured. Download it again."
mkdir -p "$W/false"; cp "$W/mirror/sherpa-onnx-moonshine-tiny-en-int8.tar.bz2" "$W/false/"
printf 'x' | dd of="$W/false/sherpa-onnx-moonshine-tiny-en-int8.tar.bz2" bs=1 seek=5000000 conv=notrunc 2>/dev/null
serve "$W/false" $((PORT + 1))
OPENTALK_LOCAL_MIRROR="http://127.0.0.1:$((PORT + 1))" drive "$root" "remove moonshine-tiny" "install moonshine-tiny" wait show >"$W/logs/3b"
has "$W/logs/3b" "failed its integrity check"
[ ! -e "$root/models/moonshine-tiny" ] && [ -z "$(ls -A "$root/work")" ] || fail "something of it is left"
rm -r "$W/false"

if [ "$(id -u)" = 0 ]; then
  echo "4. a full disk"
  tiny="$W/tiny"; mkdir -p "$tiny"; mount -t tmpfs -o size=330m tmpfs "$tiny"
  drive "$tiny/local" "install moonshine-tiny" wait show >"$W/logs/4"
  has "$W/logs/4" "the disk is too full"
  [ -z "$(find "$tiny" -type f)" ] || fail "something is left"
  # Filled by someone else while it unpacks
  umount "$tiny"; mount -t tmpfs -o size=420m tmpfs "$tiny"
  "$W/drive" "$tiny/local" "install moonshine-tiny" wait show >"$W/logs/4b" & app=$!; pids+=("$app")
  for _ in $(seq 600); do [ -d "$tiny/local/work/moonshine-tiny/x" ] && break; sleep 0.05; done
  dd if=/dev/zero of="$tiny/other" bs=1M 2>/dev/null || true
  wait "$app"
  has "$W/logs/4b" "cannot unpack the download: the disk is full"
  [ ! -e "$tiny/local/models/moonshine-tiny" ] && [ -z "$(ls -A "$tiny/local/work")" ] || fail "something is left"
  umount "$tiny"; tiny=
fi

if command -v wine >/dev/null && command -v x86_64-w64-mingw32-gcc >/dev/null; then
  echo "5. the servers for Windows"
  for u in $(grep -o 'wheel("[^"]*win_amd64.whl' "$repo/app/local/runtime.blood" | cut -d'"' -f2); do fetch "https://files.pythonhosted.org/packages/$u"; done
  fetch "$(grep -o 'https://registry.npmjs.org[^"]*' "$repo/app/local/runtime.blood")"
  LOOPBACK_TARGET=windows "$repo/tools/loopback/build.sh" "$W/lib" >/dev/null
  OPENTALK_LOOPBACK="$W/lib/ot-net.dll" "$W/drive" "$W/windows" "engine windows" | tee "$W/logs/5"
  e=$(echo "$W"/windows/runtime-*); m='..\models\test-streaming'
  cp -r "$root/models" "$W/windows/"
  for f in "$e"/*.exe; do
    objdump -p "$f" | grep "DLL Name" >"$W/logs/imports"
    has "$W/logs/imports" ot-net.dll; has "$W/logs/imports" ot-onnxrt.dll
    ! grep -qiE "WS2_32|[^-]onnxruntime" "$W/logs/imports" || fail "$f still imports the system's library"
  done
  (cd "$e" && exec env WINEPREFIX="$W/wine" WINEDEBUG=-all timeout 100 wine sherpa-onnx-online-websocket-server.exe --encoder="$m\\encoder.int8.onnx" --decoder="$m\\decoder.int8.onnx" --joiner="$m\\joiner.int8.onnx" --tokens="$m\\tokens.txt" --port=$((PORT + 2))) >"$W/logs/wine" 2>&1 & pids+=($!)
  for _ in $(seq 300); do sleep 0.2; grep -q "Listening on" "$W/logs/wine" && break; done
  ss -Htln "sport = :$((PORT + 2))" | tee "$W/logs/ss"
  grep -q " 127.0.0.1:" "$W/logs/ss" && ! grep -vq " 127.0.0.1:" "$W/logs/ss" || { tail -5 "$W/logs/wine"; fail "it does not listen on 127.0.0.1 alone"; }
  WINEPREFIX="$W/wine" wineserver -k || true
fi
echo "All is well."
