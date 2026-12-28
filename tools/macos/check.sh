#!/bin/bash
# Checks what tools/macos/bundle.sh made: signature, plist, architectures, minimum system, SDK, size
# and the disk image. A bundle with a broken seal is reported to users as "damaged", so nothing is
# published before this passes. Goes on after a finding, so that one run names all of them.
#
#   tools/macos/check.sh [path/to/OpenTalk.app [path/to/OpenTalk.dmg]]
#
# The tools here are macOS's own, not GNU's. In a basic regular expression their grep takes "$" for the end of the
# line only at the end of the whole pattern, not before "\|": use grep -E for alternatives.
set -euo pipefail
cd "$(dirname "$0")/../.."
. tools/native/config.sh
out=build/macos
app="${1:-$out/OpenTalk.app}"
dmg="${2:-$out/OpenTalk.dmg}"
exe="$app/Contents/MacOS/OpenTalk"
bridge="$app/Contents/Frameworks/librunebridge.dylib"
loopback="$app/Contents/MacOS/ot-net.dylib"
plist="$app/Contents/Info.plist"
budget=110000000 # app and Rune library, both architectures, unpacked

bad=0
fail() { echo "FAILED: $*" >&2; bad=1; }
value() { /usr/libexec/PlistBuddy -c "Print :$1" "$plist"; }
is() { local v; v="$(value "$1")" || true; [ "$v" = "$2" ] || fail "$1 is '$v', expected '$2'"; }
for f in "$plist" "$exe" "$bridge" "$loopback"; do
  [ -s "$f" ] || { echo "FAILED: $f is missing" >&2; exit 1; }
done

plutil -lint "$plist" || fail "Info.plist cannot be read"
is CFBundleIdentifier com.opentalk.OpenTalk
is CFBundleExecutable OpenTalk
is LSUIElement true
is LSEnvironment:BLOOD_THREADS 32
is LSMinimumSystemVersion "$MACOSX_DEPLOYMENT_TARGET"
is CFBundleShortVersionString "$(app_version)"
[ -n "$(value NSMicrophoneUsageDescription)" ] || fail "no microphone text: macOS would end the app at the first recording"

codesign --verify --strict --deep --verbose=2 "$app" || fail "the app's seal is broken"
info="$(codesign -d --verbose=2 "$app" 2>&1)" || fail "the app has no readable signature"
echo "$info"
grep -q "flags=.*runtime" <<< "$info" || fail "no hardened runtime"
grep -q "^Identifier=com\.opentalk\.OpenTalk$" <<< "$info" || fail "wrong signing identifier"
rights="$(codesign -d --entitlements - --xml "$app" 2>/dev/null)" || fail "the entitlements cannot be read"
grep -qF "com.apple.security.device.audio-input" <<< "$rights" || fail "no microphone entitlement"
# Without a Team ID the library can only load with library validation off; with one it must stay on
if grep -q "^TeamIdentifier=not set$" <<< "$info"; then
  grep -qF "disable-library-validation" <<< "$rights" || fail "the app could not load its library"
else
  if grep -qF "disable-library-validation" <<< "$rights"; then fail "library validation is off in a signed release"; fi
  team="$(grep '^TeamIdentifier=' <<< "$info")" || fail "the app's signature names no Team ID"
  codesign -d --verbose=2 "$bridge" 2>&1 | grep -xF -- "${team:-none}" >/dev/null || fail "app and library have different Team IDs"
fi
codesign --verify --strict "$loopback" || fail "the seal of ot-net.dylib is broken"

exe_archs="$(lipo -archs "$exe")"
[ "$(lipo -archs "$loopback" | wc -w | tr -d ' ')" = 2 ] || fail "ot-net.dylib must hold both architectures: the servers follow the Mac's own processor"
[ "$exe_archs" = "$(lipo -archs "$bridge")" ] || [ "$exe_archs" = arm64 ] || fail "app and library have different architectures"

[ "$(otool -D "$bridge" | tail -n 1)" = @rpath/librunebridge.dylib ] || fail "the library's name is $(otool -D "$bridge" | tail -n 1)"
lipo -info "$exe"
# Every half by itself: without -arch, otool may show only the one for this Mac
for file in "$exe" "$bridge" "$loopback"; do for arch in $(lipo -archs "$file"); do
  name="$(basename "$file") $arch"
  # Everything but our own libraries must come from the system
  libs="$(otool -arch "$arch" -L "$file" | awk '/^\t/ { print $1 }')" || fail "$name: otool cannot read it"
  [ -n "$libs" ] || fail "$name: otool names no library"
  if other="$(grep -Ev '^(/usr/lib/|/System/Library/|@rpath/librunebridge\.dylib$|ot-net\.dylib$)' <<< "$libs")"; then
    fail "$name links a library from the build machine: $(tr '\n' ' ' <<< "$other")"
  fi
  # The folders where libraries are looked for: the bundle's, and none of the build machine
  rpaths="$(otool -arch "$arch" -l "$file" | awk '$1 == "cmd" { rpath = ($2 == "LC_RPATH") } rpath && $1 == "path" { sub(/^ *path /, ""); sub(/ \(offset [0-9]+\)$/, ""); print }')"
  if other="$(grep '^/' <<< "$rpaths" | grep -Ev '^(/usr/lib|/System/Library)(/|$)')"; then
    fail "$name looks for libraries on the build machine: $(tr '\n' ' ' <<< "$other")"
  fi
  if [ "$file" = "$exe" ]; then
    grep -qxF "@executable_path/../Frameworks" <<< "$rpaths" || fail "$name does not look for its library in Frameworks, but in: ${rpaths:-no folder}"
  fi

  build="$(vtool -arch "$arch" -show-build "$file")" || fail "$name: vtool cannot read it"
  minos="$(awk '$1 == "minos" { print $2 }' <<< "$build")"
  sdk="$(awk '$1 == "sdk" { print $2 }' <<< "$build")"
  echo "$name: minimum macOS $minos, SDK $sdk"
  [ "$minos" = "$MACOSX_DEPLOYMENT_TARGET" ] || fail "$name needs macOS '$minos', expected $MACOSX_DEPLOYMENT_TARGET"
  # macOS gives an app the Liquid Glass look only when it was linked with this SDK or a newer one.
  major="${sdk%%.*}"
  if ! [[ "$major" =~ ^[0-9]+$ ]] || [ "$major" -lt 26 ]; then fail "$name was linked with SDK '$sdk', not 26 or newer"; fi
done; done
exe_size="$(stat -f %z "$exe")" bridge_size="$(stat -f %z "$bridge")"
size=$((exe_size + bridge_size))
echo "app $exe_size and library $bridge_size, together $size bytes (budget $budget)"
[ "$size" -le "$budget" ] || fail "app and library are $size bytes, over the budget of $budget"

for f in OpenTalk.icns LICENSE THIRD_PARTY_NOTICES.md; do [ -s "$app/Contents/Resources/$f" ] || fail "$f is missing"; done
if [ "$(value CFBundleIconName 2>/dev/null || true)" = OpenTalk ]; then
  [ -s "$app/Contents/Resources/Assets.car" ] || fail "Assets.car is missing"
fi

if [ -e "$dmg" ]; then
  [[ "$exe_archs" == *arm64* && "$exe_archs" == *x86_64* ]] || fail "the disk image must hold both architectures, not $exe_archs"
  (cd "$(dirname "$dmg")" && shasum -a 256 -c "$(basename "$dmg").sha256") || fail "the disk image is not the one its .sha256 names"
  hdiutil verify -quiet "$dmg" || fail "the disk image is damaged"
  mount="$(mktemp -d)"
  # With force when something looks into it, such as Spotlight: an image that stays open cannot be opened elsewhere
  trap 'hdiutil detach -quiet "$mount" || hdiutil detach -quiet -force "$mount" || true' EXIT
  if hdiutil attach -quiet -nobrowse -readonly -mountpoint "$mount" "$dmg"; then
    codesign --verify --strict "$mount/OpenTalk.app" || fail "the seal of the app in the disk image is broken"
    [ "$(readlink "$mount/Applications")" = /Applications ] || fail "no Applications link in the image"
  else fail "the disk image cannot be opened"; fi
  echo "disk image: $(stat -f %z "$dmg") bytes"
fi
[ "$bad" = 0 ] || exit 1
echo "bundle OK"
