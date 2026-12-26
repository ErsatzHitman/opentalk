#!/bin/bash
# End-to-end test of the on-device models on a real Mac: the pinned sherpa-onnx packages, a synthetic
# model, two small real models, the loopback confinement and the server's end with its parent.
# Needs the network, cargo and python3. It leaves nothing behind and does not touch the user's
# OpenTalk data. CI step: `run: tools/ci/local_models_mac.sh`
set -euo pipefail
cd "$(dirname "$0")/../.."

work=$(mktemp -d "${TMPDIR:-/tmp}/opentalk-local-ci.XXXXXX")
mirror=$work/mirror
web='' held=''
finish() {
    status=$?
    [ -z "$held" ] || kill -9 "$held" 2>/dev/null || true
    [ -z "$web" ] || kill "$web" 2>/dev/null || true
    if [ $status -ne 0 ]; then
        echo "== FAILED ($status); last log lines"
        tail -n 60 "$work"/home/logs/*.log "$work"/*.txt 2>/dev/null || true
    fi
    rm -rf "$work"
}
trap finish EXIT
fail() { echo "error: $*"; exit 1; }

export OPENTALK_HOME=$work/home OPENTALK_LOG=debug
mkdir "$mirror" "$OPENTALK_HOME"
echo "== $(sw_vers -productVersion) $(uname -m), $(csrutil status 2>&1 || true)"

echo "== downloads"
# the addresses and hashes live in the app; it checks the hashes itself
urls=$(grep -o "https://[^\"]*_$(uname -m)\.whl" src/stt/local/install/runtime_mac.rs)
models=https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models
for url in $urls \
    "$models/sherpa-onnx-moonshine-tiny-en-int8.tar.bz2" \
    "$models/sherpa-onnx-nemo-streaming-fast-conformer-transducer-en-480ms-int8.tar.bz2"; do
    curl -fsSL --retry 3 -o "$mirror/${url##*/}" "$url"
done
python3 -m venv "$work/venv"
"$work/venv/bin/pip" install -q --disable-pip-version-check onnx numpy
"$work/venv/bin/python" tools/make_test_ctc.py "$mirror"
ls -l "$mirror"

python3 -u -m http.server 0 --bind 127.0.0.1 --directory "$mirror" >"$work/web.txt" 2>&1 &
web=$!
web_port=''
for _ in $(seq 600); do # the server looks its own host name up first, which can take a while
    web_port=$(sed -n 's/^Serving HTTP on .* port \([0-9]*\) .*/\1/p' "$work/web.txt")
    [ -z "$web_port" ] || break
    sleep 0.1
done
[ -n "$web_port" ] || fail "the mirror did not start"
export OPENTALK_TEST_LOCAL_MIRROR=http://127.0.0.1:$web_port

echo "== build"
cargo test --locked --bin opentalk --no-run --message-format=json >"$work/build.json"
tests=$(python3 -c '
import json, sys
found = [m["executable"] for m in map(json.loads, open(sys.argv[1])) if m.get("executable") and m["profile"]["test"]]
print(found[-1])' "$work/build.json")

run() { # <test binary> <test>: the test must run and pass
    "$1" "stt::local::tests::$2" --exact --ignored --nocapture --test-threads=1 2>&1 | tee "$work/run.txt"
    grep -q '1 passed' "$work/run.txt" || fail "$2 did not run"
}

echo "== the whole engine"
run "$tests" local_engine_end_to_end

echo "== again from a hardened parent, as in the notarized app"
cp "$tests" "$work/hardened"
codesign --force --sign - --options runtime "$work/hardened"
codesign -d --verbose=2 "$work/hardened" 2>&1 | grep 'flags=.*runtime'
run "$work/hardened" local_engine_end_to_end

echo "== the server from outside: loopback only, and gone with its parent"
OPENTALK_LOCAL_DIR=$work/held-local OPENTALK_LOCAL_MIRROR=$OPENTALK_TEST_LOCAL_MIRROR \
    "$tests" stt::local::tests::local_engine_held_open --exact --ignored --nocapture >"$work/held.txt" 2>&1 &
held=$!
server=''
for _ in $(seq 120); do
    server=$(sed -n 's/^HELD \([0-9]* [0-9]*\)$/\1/p' "$work/held.txt")
    [ -z "$server" ] || break
    kill -0 "$held" 2>/dev/null || break
    sleep 1
done
[ -n "$server" ] || fail "no server started"
pid=${server% *} port=${server#* }
lsof -nP -a -p "$pid" -iTCP -sTCP:LISTEN
listens=$(lsof -nP -a -p "$pid" -iTCP -sTCP:LISTEN -Fn | sed -n 's/^n//p')
[ "$listens" = "127.0.0.1:$port" ] || fail "the server listens on: $listens"
nc -z -G 5 127.0.0.1 "$port" || fail "the server does not answer on 127.0.0.1"
lan=$(ipconfig getifaddr "$(route -n get default 2>/dev/null | sed -n 's/^ *interface: //p')" 2>/dev/null || true)
if [ -n "$lan" ]; then
    ! nc -z -G 5 "$lan" "$port" 2>/dev/null || fail "the server answers on $lan"
    echo "refused on this Mac's network address"
fi
kill -9 "$held"
wait "$held" 2>/dev/null || true
held=''
for _ in $(seq 600); do # the server looks its own host name up first, which can take a while
    kill -0 "$pid" 2>/dev/null || break
    sleep 0.1
done
! kill -0 "$pid" 2>/dev/null || { kill -9 "$pid"; fail "the server $pid outlived its killed parent"; }
echo "the server ended with its killed parent"

echo "== real models"
run "$tests" local_engine_with_real_models
echo "== all passed"
