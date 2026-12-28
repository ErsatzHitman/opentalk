#!/bin/bash
# Installs and starts the finished packages on a clean Linux system, as root in a container of its own: it installs
# system packages. Follows the advice install.sh gives when a library is missing, so wrong package names show here.
#
#   tools/linux/smoke.sh DIR       DIR holds OpenTalk-linux-<arch>.tar.gz and OpenTalk-<arch>.AppImage
set -euo pipefail
dl=$(cd "$1" && pwd) arch=$(uname -m)
cd "$(dirname "$0")/../.."; repo=$PWD
work=$(mktemp -d); trap 'rm -rf "$work"' EXIT
export HOME="$work/home of a user"; mkdir "$HOME"
fail() { echo "FAILED: $*" >&2; exit 1; }
installs() { # COMMAND printed by install.sh
  local words; read -ra words <<< "$1"
  [ "${words[0]}" = sudo ] || fail "no command for this system: $1"
  words=("${words[@]:1}")
  echo "== ${words[*]}"
  DEBIAN_FRONTEND=noninteractive "${words[@]}" -y >/dev/null
}

# What the test itself needs
if command -v apt-get >/dev/null; then
  apt-get update -qq; DEBIAN_FRONTEND=noninteractive apt-get install -y -qq xvfb xauth dbus-x11 ca-certificates perl >/dev/null
else dnf install -y -q xorg-x11-server-Xvfb xorg-x11-xauth dbus-x11 dbus-daemon ca-certificates perl-interpreter tar gzip findutils >/dev/null; fi
desktop=(xvfb-run -a dbus-run-session --)

(cd "$dl" && sha256sum -c ./*.sha256)
tar -xzf "$dl/OpenTalk-linux-$arch.tar.gz" -C "$work"
for _ in 1 2; do # once more after the advice was followed
  if "$work/opentalk/install.sh" 2> "$work/said"; then rc=0; else rc=$?; fi
  cat "$work/said"
  if ! grep -q '^  sudo ' "$work/said"; then break; fi
  while read -r line; do installs "$line"; done < <(grep '^  sudo ' "$work/said")
done
[ "$rc" = 0 ] || fail "install.sh"
[ -x "$HOME/.local/bin/opentalk" ] || fail "no program in ~/.local/bin"

echo "== installed"; "$repo/tools/ci/selftest.sh" "${desktop[@]}" "$HOME/.local/bin/opentalk"
echo "== AppImage"; cp "$dl/OpenTalk-$arch.AppImage" "$work/"; chmod +x "$work/OpenTalk-$arch.AppImage"
# Unpacks itself instead of using FUSE, which a container lacks
APPIMAGE_EXTRACT_AND_RUN=1 "$repo/tools/ci/selftest.sh" "${desktop[@]}" "$work/OpenTalk-$arch.AppImage"
echo "== uninstall"; "$work/opentalk/install.sh" --uninstall
for left in .local/lib/opentalk .local/bin/opentalk .local/share/applications/com.opentalk.OpenTalk.desktop; do
  [ ! -e "$HOME/$left" ] || fail "$left is still in the home folder"
done
echo "smoke test ok"
