#!/usr/bin/env bash
# Puts the libraries that are not in git into the packages that link them:
#   app/ui/vendor/{linux,mac,win}   the Rune bridge
#   app/seal/native                 libsodium, static
#   app/net/vendor/win-x64          libcurl for Windows
#   app/tearkit/vendor/lib/*        Tear's property tests
#
#   tools/dev/vendor.sh
#
# With OPENTALK_VENDOR=<folder>, laid out like app/ (another checkout's app/ will do), files come from there.
# Otherwise from this checkout's bridge/target/release, then from OPENTALK_BUILT, a folder that checkouts on one
# machine share: a library put into its vendor/ (laid out like app/) goes before the older ones beside it.
# A bridge for one protocol only goes into its vendor-<number>/, so that checkouts of before and after a new
# number find each their own.
# What this system needs and nobody has is built by tools/native/build.sh. A missing library of another
# system is only reported.
# Files are copied, because Blood refuses links, and only when they differ.
set -euo pipefail
cd "$(dirname "$0")/../.."
built=${OPENTALK_BUILT:-/tmp/claude-0/s/600662639169/scratchpad/port}

case "$(uname -s)" in
  Linux) os=linux ;;
  Darwin) os=mac ;;
  MINGW*|MSYS*) os=win ;;
  *) echo "unknown system $(uname -s)" >&2; exit 1 ;;
esac

protocol=$(sed -n 's/^pub const ABI: u32 = \([0-9]*\);.*/\1/p' bridge/src/wire.rs)
failed=0
# lib SYSTEMS PART FILE SOURCE...: fills app/FILE from the first source that exists
lib() {
  local systems=" $1 " part=$2 to="app/$3" name=$3 from='' s; shift 3
  if [ -n "${OPENTALK_VENDOR:-}" ]; then set -- "$OPENTALK_VENDOR/$name"
  else set -- "bridge/target/release/${name##*/}" "$built/vendor-$protocol/$name" "$built/vendor/$name" "$@"; fi
  for s in "$@"; do if [ -f "$s" ]; then from=$s; break; fi; done
  if [ -n "$from" ]; then
    if [ ! -L "$to" ] && cmp -s "$from" "$to"; then return; fi
    mkdir -p "$(dirname "$to")"
    # Renamed into place: a program that has the old file open keeps it
    cp -L "$from" "$to.new.$$"; mv -f "$to.new.$$" "$to"
    echo "$to from $from"
  elif [ -f "$to" ]; then :
  elif [[ "$systems" != *" $os "* ]]; then echo "$to: missing, needed only to link for${systems% }"
  elif [ ! -x tools/native/build.sh ]; then echo "$to: missing, and there is no tools/native/build.sh to build it" >&2; failed=1
  else
    echo "$to: building"
    if ! tools/native/build.sh "$part" || [ ! -f "$to" ]; then echo "$to: could not be built" >&2; failed=1; fi
  fi
}

lib linux bridge ui/vendor/linux/librunebridge.so \
  "$built/bridge/runebridge/target/release/librunebridge.so" "$built/ship/prebuilt/linux/librunebridge.so"
lib mac bridge ui/vendor/mac/librunebridge.dylib "$built/ship/prebuilt/mac/librunebridge.dylib"
lib win bridge ui/vendor/win/runebridge.dll "$built/ship/prebuilt/win/runebridge.dll"
lib win bridge ui/vendor/win/runebridge.lib "$built/ship/prebuilt/win/runebridge.lib"
# One folder for two systems: the file is that of the system this runs on
if [ $os != win ]; then lib "linux mac" sodium seal/native/libsodium_static.a "$built/system/lin/native/libsodium_static.a"; fi
lib win curl net/vendor/win-x64/libcurl.lib "$built/net/ws/net/vendor/win-x64/libcurl.lib"
for t in linux:linux/libtear_pbt_ffi.a mac:macos/libtear_pbt_ffi.a win:windows/tear_pbt_ffi.lib; do
  lib "${t%%:*}" tear "tearkit/vendor/lib/${t#*:}" "$built/tear/blood/tearkit/vendor/lib/${t#*:}"
done
exit $failed
