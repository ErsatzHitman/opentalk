#!/bin/bash
# End-to-end test of the on-device models on a real Mac: the pinned sherpa-onnx packages, two small real models, the
# confinement of the server and its end with OpenTalk. app/local/testdata/real.sh does the same and more on Linux.
#
#   tools/ci/local_models_mac.sh --build DIR   puts the driver (app/local/main.blood) for both architectures into DIR
#   tools/ci/local_models_mac.sh DIR           runs it. An Intel Mac can only do this: Blood has no toolchain for it.
#
# Needs the network, and for --build what tools/native/build.sh made. It does not touch the user's OpenTalk data.
set -euo pipefail
cd "$(dirname "$0")/../.."
fail() { echo "error: $*" >&2; exit 1; }

if [ "$1" = --build ]; then
  out=$2; mkdir -p "$out"; out=$(cd "$out" && pwd); cc=$PWD/tools/macos/cc/clang
  (cd app && BLOOD_CC="$cc" blood build local.main --target macos-arm64 -o "$out/drive-macos-arm64")
  # As in bundle.sh: the CPU of this Mac says nothing about an Intel one
  (cd app && BLOOD_CC="$cc" BLOOD_CPU=generic blood build local.main --target macos-x64 -o "$out/drive-macos-x64")
  lipo -create -output "$out/drive" "$out/drive-macos-arm64" "$out/drive-macos-x64"; rm "$out"/drive-macos-*
  cp build/native/loopback/ot-net.dylib "$out/"
  exit
fi

work=$(mktemp -d "${TMPDIR:-/tmp}/opentalk-local-ci.XXXXXX") app='' server=''
finish() {
  status=$?
  for p in $app $server; do kill -9 "$p" 2>/dev/null || true; done
  if [ $status -ne 0 ]; then tail -n 60 "$work"/*.txt "$work"/local/server.log 2>/dev/null || true; fi
  rm -rf "$work"
}
trap finish EXIT
echo "== $(sw_vers -productVersion) $(uname -m)"
# As in the notarized app: a hardened parent must still get its library into the server. The file mode does not
# survive the way through an artifact.
cp "$1/drive" "$1/ot-net.dylib" "$work/"; chmod +x "$work/drive"
codesign --force --sign - --options runtime "$work/drive"
export OPENTALK_LOOPBACK=$work/ot-net.dylib
wav=$PWD/tests/fixtures/tts_clean.wav root=$work/local
mkdir "$root"

echo "== install, transcribe, stream"
"$work/drive" --with-test-model "$root" "install moonshine-tiny" "install test-streaming" wait \
  "transcribe moonshine-tiny $wav" "stream test-streaming $wav" show | tee "$work/run.txt"
[ "$(grep -ciE 'heard:.*quarterly report.*end of day' "$work/run.txt")" = 2 ] || fail "wrong words"

echo "== the server from outside: 127.0.0.1 only, and gone with its killed parent"
"$work/drive" "$root" "warm moonshine-tiny" "sleep 120000" >"$work/held.txt" 2>&1 &
app=$!
listens=''
for _ in $(seq 300); do # it looks its own host name up first, which can take a while
  server=$(pgrep -P "$app" -f websocket-server || true)
  [ -z "$server" ] || listens=$(lsof -nP -a -p "$server" -iTCP -sTCP:LISTEN -Fn | sed -n 's/^n//p' || true)
  [ -z "$listens" ] || break
  sleep 0.2
done
[ -n "$listens" ] || fail "no server started"
echo "it listens on $listens"
case "$listens" in *$'\n'*) fail "more than one address" ;; 127.0.0.1:*) ;; *) fail "not the loopback address" ;; esac
kill -9 "$app"; wait "$app" 2>/dev/null || true; app=''
for _ in $(seq 100); do kill -0 "$server" 2>/dev/null || break; sleep 0.1; done
! kill -0 "$server" 2>/dev/null || fail "the server $server outlived its killed parent"
server=''
echo "== all passed"
