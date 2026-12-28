#!/bin/bash
# Checks what tools/macos/bundle.sh made: signature, plist, architectures, minimum system, SDK, size
# and the disk image. A bundle with a broken seal is reported to users as "damaged", so nothing is
# published before this passes.
#
#   tools/macos/check.sh [path/to/OpenTalk.app [path/to/OpenTalk.dmg]]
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

fail() { echo "FAILED: $*" >&2; exit 1; }
value() { /usr/libexec/PlistBuddy -c "Print :$1" "$plist"; }
is() { [ "$(value "$1")" = "$2" ] || fail "$1 is '$(value "$1")', expected '$2'"; }

plutil -lint "$plist"
is CFBundleIdentifier com.opentalk.OpenTalk
is CFBundleExecutable OpenTalk
is LSUIElement true
is LSEnvironment:BLOOD_THREADS 32
is LSMinimumSystemVersion "$MACOSX_DEPLOYMENT_TARGET"
is CFBundleShortVersionString "$(app_version)"
[ -n "$(value NSMicrophoneUsageDescription)" ] || fail "no microphone text: macOS would end the app at the first recording"

codesign --verify --strict --deep --verbose=2 "$app"
info="$(codesign -d --verbose=2 "$app" 2>&1)"
echo "$info"
grep -q "flags=.*runtime" <<< "$info" || fail "no hardened runtime"
grep -q "^Identifier=com.opentalk.OpenTalk$" <<< "$info" || fail "wrong signing identifier"
codesign -d --entitlements - --xml "$app" 2>/dev/null | grep "com.apple.security.device.audio-input" >/dev/null || fail "no microphone entitlement"
# Without a Team ID the library can only load with library validation off; with one it must stay on
if grep -q "^TeamIdentifier=not set$" <<< "$info"; then
  codesign -d --entitlements - --xml "$app" 2>/dev/null | grep "disable-library-validation" >/dev/null || fail "the app could not load its library"
else
  if codesign -d --entitlements - --xml "$app" 2>/dev/null | grep "disable-library-validation" >/dev/null; then fail "library validation is off in a signed release"; fi
  codesign -d --verbose=2 "$bridge" 2>&1 | grep -F "$(grep '^TeamIdentifier=' <<< "$info")" >/dev/null || fail "app and library have different Team IDs"
fi
codesign --verify --strict "$loopback"
[ "$(lipo -archs "$loopback" | wc -w | tr -d ' ')" = 2 ] || fail "ot-net.dylib must hold both architectures: the servers follow the Mac's own processor"
otool -l "$exe" | grep -F "path @executable_path/../Frameworks " >/dev/null || fail "the program does not look for its library in Frameworks"
[ "$(otool -D "$bridge" | tail -n 1)" = @rpath/librunebridge.dylib ] || fail "the library's name is $(otool -D "$bridge" | tail -n 1)"
[ "$(lipo -archs "$exe")" = "$(lipo -archs "$bridge")" ] || [ "$(lipo -archs "$exe")" = arm64 ] || fail "app and library have different architectures"
# Everything else must come from the system
if otool -L "$exe" "$bridge" "$loopback" | awk '/^\t/ { print $1 }' | grep -v '^/usr/lib/\|^/System/Library/\|^@rpath/librunebridge.dylib$\|^ot-net.dylib$'; then fail "a library from the build machine is linked"; fi

lipo -info "$exe"
for file in "$exe" "$bridge" "$loopback"; do for arch in $(lipo -archs "$file"); do
  build="$(vtool -arch "$arch" -show-build "$file")"
  minos="$(awk '$1 == "minos" { print $2 }' <<< "$build")"
  sdk="$(awk '$1 == "sdk" { print $2 }' <<< "$build")"
  echo "$(basename "$file") $arch: minimum macOS $minos, SDK $sdk"
  [ "$minos" = "$MACOSX_DEPLOYMENT_TARGET" ] || fail "$arch needs macOS $minos"
  # macOS gives an app the Liquid Glass look only when it was linked with this SDK or a newer one.
  [ "${sdk%%.*}" -ge 26 ] || fail "$arch was linked with SDK $sdk"
done; done
size="$(($(stat -f %z "$exe") + $(stat -f %z "$bridge")))"
echo "app and library: $size bytes (budget $budget)"
[ "$size" -le "$budget" ] || fail "over the size budget"

for f in OpenTalk.icns LICENSE THIRD_PARTY_NOTICES.md; do [ -s "$app/Contents/Resources/$f" ] || fail "$f is missing"; done
if [ "$(value CFBundleIconName 2>/dev/null || true)" = OpenTalk ]; then
  [ -s "$app/Contents/Resources/Assets.car" ] || fail "Assets.car is missing"
fi

if [ -e "$dmg" ]; then
  archs="$(lipo -archs "$exe")"
  [[ "$archs" == *arm64* && "$archs" == *x86_64* ]] || fail "the disk image must hold both architectures, not $archs"
  hdiutil verify -quiet "$dmg"
  mount="$(mktemp -d)"
  hdiutil attach -quiet -nobrowse -readonly -mountpoint "$mount" "$dmg"
  trap 'hdiutil detach -quiet "$mount" || true' EXIT
  codesign --verify --strict "$mount/OpenTalk.app"
  [ "$(readlink "$mount/Applications")" = /Applications ] || fail "no Applications link in the image"
  (cd "$(dirname "$dmg")" && shasum -a 256 -c "$(basename "$dmg").sha256")
  echo "disk image: $(stat -f %z "$dmg") bytes"
fi
echo "bundle OK"
