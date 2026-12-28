#!/bin/bash
# Tests install.sh with a stand-in for the program, in a home folder whose name needs quoting. ldd, ldconfig and
# apt-get are stand-ins too, so nothing here depends on, or changes, the machine.
#   tools/linux/test_install.sh
set -euo pipefail
cd "$(dirname "$0")/../.."
root=$(mktemp -d); trap 'rm -rf "$root"' EXIT
id=com.opentalk.OpenTalk failed=0 cases=0 name=''
wrong() { echo "FAILED: $name: $*" >&2; failed=1; }

start() { # NAME: an unpacked folder, a home folder and a machine that has everything
  name=$1 cases=$((cases + 1)) tmp=$(mktemp -d "$root/case.XXXXXX")
  home="$tmp/a \"b\" \$HOME \`c\` 100% d\\e|&" pack="$tmp/un packed/opentalk" bin="$tmp/bin"
  mkdir -p "$home" "$pack/lib" "$pack/share/applications" "$pack/share/icons/hicolor/64x64/apps" "$bin"
  printf '#!/bin/sh\necho one\n' > "$pack/opentalk"; chmod +x "$pack/opentalk"
  : > "$pack/lib/librunebridge.so"; echo png > "$pack/share/icons/hicolor/64x64/apps/$id.png"
  cp "assets/linux/$id.desktop" "$pack/share/applications/"; cp tools/linux/install.sh "$pack/"
  for f in sh basename cat chmod cp dirname grep head ln mkdir mv readlink rm sed sort; do ln -s "$(command -pv $f)" "$bin/$f"; done
  tool ldd 'echo "	libc.so.6 => /lib/libc.so.6 (0x0)"'
  tool ldconfig 'for l in vulkan.so.1 xkbcommon.so.0 xkbcommon-x11.so.0 wayland-client.so.0; do echo "	lib$l (libc6,x86-64) => /lib/lib$l"; done'
  tool apt-get 'exit 9'; tool apt-cache 'echo "  Candidate: 1.2"'
}
tool() { printf '#!/bin/sh\n%s\n' "$2" > "$bin/$1"; chmod +x "$bin/$1"; }
install() { rc=0; env -i HOME="$home" PATH="$bin" "${more[@]}" "$pack/install.sh" "$@" > "$tmp/said" 2>&1 || rc=$?; }
passes() { [ $rc = 0 ] || { wrong "exit code $rc"; cat "$tmp/said"; }; }
stops() { [ $rc != 0 ] || wrong "did not stop"; [ ! -e "$home/.local/lib/opentalk" ] || wrong "installed all the same"; }
says() { grep -qF -- "$1" "$tmp/said" || { wrong "did not say '$1'"; cat "$tmp/said"; }; }
silent_about() { if grep -qF -- "$1" "$tmp/said"; then wrong "said '$1'"; fi; }
more=(LC_ALL=C.UTF-8)

start "install, update, uninstall"
install; passes; silent_about missing; says "run: $home/.local/bin/opentalk"
[ "$("$home/.local/bin/opentalk")" = one ] || wrong "the program does not start"
entry="$home/.local/share/applications/$id.desktop"
# As the desktop reads it: first the string, where a backslash stands before another one or s, n, t, r and nothing
# else, then the quotes of Exec, then %%
got=$(python3 -c '
import re, sys
line = next(l for l in open(sys.argv[1], encoding="utf-8").read().split("\n") if l.startswith("Exec="))[5:]
assert re.fullmatch(r"(\\[\\sntr]|[^\\])*", line), "not a string of a desktop entry: " + line
line = line.replace("\\\\", "\\")
assert line[0] == line[-1] == "\""
print(re.sub(r"\\([\"`$\\])", r"\1", line[1:-1]).replace("%%", "%"))' "$entry")
[ "$got" = "$home/.local/lib/opentalk/opentalk" ] || wrong "Exec means $got"
[ -s "$home/.local/share/icons/hicolor/64x64/apps/$id.png" ] || wrong "no icon"
printf '#!/bin/sh\necho two\n' > "$pack/opentalk"; : > "$home/.local/lib/opentalk/old file"
install; passes
[ "$("$home/.local/bin/opentalk")" = two ] || wrong "the old program stayed"
[ ! -e "$home/.local/lib/opentalk/old file" ] || wrong "a file of the old version stayed"
mkdir -p "$home/.local/share/opentalk" "$home/.config/autostart"; echo data > "$home/.local/share/opentalk/config.json"; : > "$home/.config/autostart/opentalk.desktop"
install --uninstall; passes
[ "$(cd "$home" && find . -type f -o -type l)" = ./.local/share/opentalk/config.json ] || wrong "left: $(cd "$home" && find . -type f -o -type l)"

start "somebody else's opentalk in ~/.local/bin stays when we go"
mkdir -p "$home/.local/bin"; echo other > "$home/.local/bin/opentalk"; install --uninstall; passes
[ "$(cat "$home/.local/bin/opentalk")" = other ] || wrong "removed"

start "a library is missing"
tool ldd 'echo "	libpulse.so.0 => not found"'
install; stops; says libpulse.so.0; says "sudo apt-get install libcurl4t64"

start "the system is too old"
tool ldd 'echo "$1: /lib/libc.so.6: version \`GLIBC_2.34'"'"' not found (required by $1)" >&2; exit 1'
install; stops; says "too old"; silent_about "apt-get"

start "Vulkan is missing"
tool ldconfig 'echo "	libc.so.6"'
install; passes; says "libvulkan.so.1"; says "sudo apt-get install libvulkan1 mesa-vulkan-drivers"

start "only the keyboard on X11 is missing"
tool ldconfig 'for l in vulkan.so.1 xkbcommon.so.0 wayland-client.so.0; do echo "	lib$l (libc6,x86-64) => /lib/lib$l"; done'
install; passes; says "missing: libxkbcommon-x11.so.0. Install"; says "libxkbcommon-x11-0"

[ $failed != 0 ] || echo "install.sh: all $cases cases pass"
exit $failed
