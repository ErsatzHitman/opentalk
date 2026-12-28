#!/bin/bash
# Tests the library made by build.sh on the system it was made for.
#
#   tools/loopback/test.sh DIR       DIR holds ot-net.*
#
# NEED_IPV6=1 (CI) fails where the system has no IPv6; without it that part is reported as not run.
# LOOPBACK_TARGET=windows tests the DLL under Wine.
set -euo pipefail
dir=$(cd "$1" && pwd); cd "$(dirname "$0")"
tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
fail() { echo "FAILED: $*" >&2; exit 1; }

case "${LOOPBACK_TARGET:-$(uname -s)}" in
  Linux) lib=$dir/ot-net.so variable=LD_PRELOAD ;;
  Darwin) lib=$dir/ot-net.dylib variable=DYLD_INSERT_LIBRARIES
    [ "$(lipo -archs "$lib" | tr ' ' '\n' | sort | tr '\n' ' ')" = "arm64 x86_64 " ] || fail "$lib does not hold both architectures" ;;
  *)
    cc=${CC:-x86_64-w64-mingw32-gcc} wine=(); command -v "$cc" >/dev/null || cc=gcc
    [ -z "${LOOPBACK_TARGET:-}" ] || wine=(wine)
    "$cc" -Os -s test.c -lws2_32 -o "$tmp/test.exe"; cp "$dir/ot-net.dll" "$tmp/"
    (cd "$tmp" && ${wine[@]+"${wine[@]}"} ./test.exe); exit ;;
esac

cp "$lib" "$tmp/"; lib=$tmp/$(basename "$lib")
${CC:-cc} -Wall -Wextra -Werror -o "$tmp/server" test_unix.c -pthread

env "$variable=$lib" "$tmp/server" serve > "$tmp/out" 2> "$tmp/err" || { cat "$tmp/err"; fail "the server"; }
cat "$tmp/out"
[ "$(head -n 1 "$tmp/err")" = "ot-net: loopback only" ] || fail "the first line is not the marker: $(cat "$tmp/err")"

# The library's folder may have spaces and colons in its name, which LD_PRELOAD cannot hold
if [ "$variable" = LD_PRELOAD ]; then
  mkdir "$tmp/a b:c"; cp "$lib" "$tmp/a b:c/"
  (cd "$tmp/a b:c" && LD_PRELOAD=./ot-net.so "$tmp/server" serve) >/dev/null 2> "$tmp/err" || { cat "$tmp/err"; fail "started from the library's folder"; }
  [ "$(head -n 1 "$tmp/err")" = "ot-net: loopback only" ] || fail "not loaded from a folder with spaces"
fi

{ OT_NET_VARIABLE=$variable OT_NET=$lib "$tmp/server" parent > "$tmp/pid" 2>/dev/null || true; } 2>/dev/null
pid=$(sed -n 's/^\([0-9][0-9]*\)$/\1/p' "$tmp/pid"); [ -n "$pid" ] || fail "the server did not stay after the thread that started it ended"
for _ in $(seq 50); do
  if ! kill -0 "$pid" 2>/dev/null || [[ "$(ps -o stat= -p "$pid")" == Z* ]]; then echo "the server ended with its killed parent"; exit 0; fi
  sleep 0.1
done
kill -9 "$pid"; fail "the server outlived its parent"
