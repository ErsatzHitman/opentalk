#!/bin/sh
# Installs OpenTalk for this user, without root. Run it from the unpacked folder.
#   ./install.sh               installs or updates
#   ./install.sh --uninstall   removes the program; settings, keys and history stay
# The program goes to ~/.local/lib/opentalk and not to ~/.local/share/opentalk, which holds the user's data.
set -eu
id=com.opentalk.OpenTalk
here=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd)
data=${XDG_DATA_HOME:-$HOME/.local/share}
lib=$HOME/.local/lib/opentalk bin=$HOME/.local/bin
entry=$data/applications/$id.desktop
PATH=$PATH:/usr/sbin:/sbin # where Debian has ldconfig, which it leaves out of a user's PATH

refresh() {
  if command -v update-desktop-database >/dev/null; then update-desktop-database -q "$data/applications" || true; fi
  if command -v gtk-update-icon-cache >/dev/null; then gtk-update-icon-cache -q -t "$data/icons/hicolor" 2>/dev/null || true; fi
}

if [ "${1:-}" = --uninstall ]; then
  rm -rf "$lib" "$lib.new" "$lib.old"
  if [ "$(readlink "$bin/opentalk" 2>/dev/null || true)" = "$lib/opentalk" ]; then rm -f "$bin/opentalk"; fi
  rm -f "$entry" "$data"/icons/hicolor/*/apps/"$id.png" "${XDG_CONFIG_HOME:-$HOME/.config}/autostart/opentalk.desktop"
  refresh
  printf 'OpenTalk is removed. Your settings and history are still in %s.\n' "$data/opentalk"
  exit 0
fi

[ -x "$here/opentalk" ] || { echo "run this from the unpacked OpenTalk folder" >&2; exit 1; }
[ "$here" != "$lib" ] || { echo "run this from the downloaded folder, not from $lib" >&2; exit 1; }

# Prints the command that installs what is missing: $1 libraries or windows
packages() {
  if command -v apt-get >/dev/null; then
    case $1 in
      libraries)
        # Since Debian 13 and Ubuntu 24.04 some names end in t64
        if apt-cache policy libasound2t64 2>/dev/null | grep -q 'Candidate: [0-9]'; then set -- libcurl4t64 libssl3t64 libasound2t64
        else set -- libcurl4 libssl3 libasound2; fi
        set -- "$@" libpulse0 libdbus-1-3 libxcb1 libxcb-xinput0 libxcb-xtest0 libxcb-xfixes0 ;;
      windows) set -- libvulkan1 mesa-vulkan-drivers libxkbcommon0 libxkbcommon-x11-0 libwayland-client0 ;;
    esac
    echo "  sudo apt-get install $*"
  elif command -v dnf >/dev/null; then
    case $1 in
      libraries) echo "  sudo dnf install libcurl openssl-libs alsa-lib pulseaudio-libs dbus-libs libxcb" ;;
      windows) echo "  sudo dnf install vulkan-loader mesa-vulkan-drivers libxkbcommon libxkbcommon-x11 libwayland-client" ;;
    esac
  elif command -v pacman >/dev/null; then
    case $1 in
      libraries) echo "  sudo pacman -S curl openssl alsa-lib libpulse dbus libxcb" ;;
      windows) echo "  sudo pacman -S vulkan-icd-loader libxkbcommon libxkbcommon-x11 wayland        and the Vulkan driver of your graphics card" ;;
    esac
  else echo "  (use your package manager)"; fi
}

# A library that is missing would stop the program before it can show anything
if command -v ldd >/dev/null; then
  linked=$(ldd "$here/opentalk" "$here/lib/librunebridge.so" 2>&1 || true)
  # Of the libraries here only the system's own C library can be older than the program needs
  if printf '%s\n' "$linked" | grep -q 'version .GLIBC_[0-9.]*. not found'; then
    echo "This Linux is too old for OpenTalk, which needs glibc 2.34 or newer: Ubuntu 22.04, Debian 12, RHEL 9 or later." >&2
    exit 1
  fi
  missing=$(printf '%s\n' "$linked" | sed -n 's/^[[:space:]]*\(.*\) => not found.*/\1/p' | sort -u)
  if [ -n "$missing" ]; then
    echo "OpenTalk needs libraries that are not installed:" >&2; echo "$missing" | sed 's/^/    /' >&2
    echo "Install them and run this again:" >&2; packages libraries >&2
    exit 1
  fi
fi

# Opened at run time, so ldd does not list them. Without Vulkan and a driver for it no window can be drawn; the others
# are for the keyboard (the second only on X11) and for Wayland. Any may be missing where the desktop does not use it.
if command -v ldconfig >/dev/null; then
  there=$(ldconfig -p 2>/dev/null || true) missing=''
  for so in libvulkan.so.1 libxkbcommon.so.0 libxkbcommon-x11.so.0 libwayland-client.so.0; do
    case $there in *"$so "*) ;; *) missing="$missing $so" ;; esac
  done
  if [ -n "$missing" ]; then
    echo "Note: to open its windows OpenTalk needs libraries that seem to be missing:$missing. Install them with:" >&2
    packages windows >&2
  fi
fi

# Swapped in as a whole, so that a running copy keeps its files and a failure leaves the old version
mkdir -p "$bin" "$(dirname "$lib")" "$data/applications"
rm -rf "$lib.new" "$lib.old"
cp -R "$here" "$lib.new"
if [ -e "$lib" ]; then mv "$lib" "$lib.old"; fi
mv "$lib.new" "$lib"
rm -rf "$lib.old"
ln -sfn "$lib/opentalk" "$bin/opentalk"

for png in "$here"/share/icons/hicolor/*/apps/"$id.png"; do
  dir=$data/icons/hicolor/$(basename "$(dirname "$(dirname "$png")")")/apps
  mkdir -p "$dir"; cp "$png" "$dir/"
done
# Inside the quotes of Exec, `"`, `` ` ``, `$` and `\` need a backslash, and a backslash in the file is written twice
exec_path=$(printf '%s' "$lib/opentalk" | sed 's/\\/&&&&/g; s/["`$]/\\\\&/g; s/%/%%/g')
sed_path=$(printf '%s' "$exec_path" | sed 's/[\\|&]/\\&/g')
sed "s|^Exec=.*|Exec=\"$sed_path\"|" "$here/share/applications/$id.desktop" > "$entry.new"
mv "$entry.new" "$entry"
refresh
printf 'OpenTalk is installed. Start it from the application menu, or run: %s\n' "$bin/opentalk"
