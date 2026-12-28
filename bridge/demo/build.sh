#!/usr/bin/env bash
# Builds the demo into bridge/target/demo, library beside it.
#
#   bridge/demo/build.sh [linux-x64 | windows-x64 | macos-arm64 ...]     default: this machine
#
# Needs the library in app/ui/vendor (tools/dev/vendor.sh). Blood wants the members of a workspace in one
# folder, so this makes one with copies of tree and ui.
set -euo pipefail
command -v blood >/dev/null || PATH="$HOME/.blood/bin:$PATH"
here=$(cd "$(dirname "$0")" && pwd)
app=$here/../../app
out=$here/../target/demo
rm -rf "$out"
mkdir -p "$out/demo"
cp "$here"/*.blood "$out/demo/"
cp -R "$app/tree" "$app/ui" "$out/"
version=$(sed -n 's/.*toolchain: "\(.*\)".*/\1/p' "$app/workspace.blood")
printf 'Workspace {\n    toolchain: "%s"\n    members: ["demo", "tree", "ui"]\n}\n' "$version" >"$out/workspace.blood"
cd "$out"
case "${1:-$(uname -s)}" in
  linux* | Linux) lib=linux/librunebridge.so ;;
  macos* | Darwin) lib=mac/librunebridge.dylib ;;
  *) lib=win/runebridge.dll ;;
esac
blood check
blood build demo.main ${1:+--target "$1"} -o "$out/bin"
cp "ui/vendor/$lib" "$out/"
ls "$out"
