#!/bin/bash
# Builds the library that keeps the local speech server on 127.0.0.1 and ends it with OpenTalk.
#
#   tools/loopback/build.sh OUT_DIR
#
# Writes ot-net.so, ot-net.dylib (both architectures) or ot-net.dll for the system it runs on; on Windows run it in
# Git Bash. The library goes beside OpenTalk's program. On Windows OpenTalk copies it to the server, which has none
# of our other files, so it must need nothing but Windows itself.
#
# From Linux, LOOPBACK_TARGET=windows makes the DLL too (mingw-w64).
set -euo pipefail
cd "$(dirname "$0")"
here=$PWD; cd - >/dev/null; mkdir -p "$1"; out=$(cd "$1" && pwd); cd "$here"
warn=(-Wall -Wextra -Werror)

case "${LOOPBACK_TARGET:-$(uname -s)}" in
  Linux)
    cc=${CC:-cc}; command -v "$cc" >/dev/null || cc=clang
    "$cc" -shared -fPIC -Os -s "${warn[@]}" -fvisibility=hidden -Wl,-soname,ot-net.so -o "$out/ot-net.so" socket_linux.c -pthread ;;
  Darwin)
    # Both, also when one half of OpenTalk is built: the servers follow the Mac's own processor
    xcrun --sdk macosx clang -dynamiclib -arch arm64 -arch x86_64 "-mmacosx-version-min=${MACOSX_DEPLOYMENT_TARGET:-15.0}" \
      -Os "${warn[@]}" -fvisibility=hidden -install_name ot-net.dylib -o "$out/ot-net.dylib" socket_macos.c
    codesign --force --sign - --timestamp=none "$out/ot-net.dylib" ;;
  MINGW*|MSYS*|windows)
    # MinGW and not Clang: lld-link gives forwarded functions other ordinals than socket.def says, and the servers
    # import by ordinal. No C runtime, so no entry point either.
    cc=${CC:-x86_64-w64-mingw32-gcc}; command -v "$cc" >/dev/null || cc=gcc
    "$cc" -shared -Os -s "${warn[@]}" -fno-builtin -nostdlib -Wl,-e,0 -Wl,--no-insert-timestamp -Wl,--nxcompat,--dynamicbase,--high-entropy-va \
      -o "$out/ot-net.dll" socket.c socket.def -lws2_32 ;;
  *) echo "unknown system" >&2; exit 1 ;;
esac
ls -l "$out"/ot-net.*
