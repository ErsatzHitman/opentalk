#!/bin/bash
# Checks what tools/macos/bundle.sh made: signature, plist, architectures, minimum system, SDK, size
# and the disk image. A bundle with a broken seal is reported to users as "damaged", so nothing is
# published before this passes.
#
#   tools/macos/check.sh [path/to/OpenTalk.app [path/to/OpenTalk.dmg]]
set -euo pipefail
cd "$(dirname "$0")/../.."
out="${CARGO_TARGET_DIR:-target}/macos"
app="${1:-$out/OpenTalk.app}"
dmg="${2:-$out/OpenTalk.dmg}"
exe="$app/Contents/MacOS/OpenTalk"
plist="$app/Contents/Info.plist"
budget=16000000 # both architectures; opentalk.exe has 8,000,000 for one

fail() { echo "FAILED: $*" >&2; exit 1; }
value() { /usr/libexec/PlistBuddy -c "Print :$1" "$plist"; }
is() { [ "$(value "$1")" = "$2" ] || fail "$1 is '$(value "$1")', expected '$2'"; }

plutil -lint "$plist"
is CFBundleIdentifier com.opentalk.OpenTalk
is CFBundleExecutable OpenTalk
is LSUIElement true
is LSMinimumSystemVersion 13.0
is CFBundleShortVersionString "$(sed -n 's/^version = "\(.*\)"/\1/p' Cargo.toml | head -n 1)"
[ -n "$(value NSMicrophoneUsageDescription)" ] || fail "no microphone text: macOS would end the app at the first recording"

codesign --verify --strict --verbose=2 "$app"
info="$(codesign -d --verbose=2 "$app" 2>&1)"
echo "$info"
grep -q "flags=.*runtime" <<< "$info" || fail "no hardened runtime"
grep -q "^Identifier=com.opentalk.OpenTalk$" <<< "$info" || fail "wrong signing identifier"
codesign -d --entitlements - --xml "$app" 2>/dev/null | grep "com.apple.security.device.audio-input" >/dev/null || fail "no microphone entitlement"

lipo -info "$exe"
for arch in $(lipo -archs "$exe"); do
  build="$(vtool -arch "$arch" -show-build "$exe")"
  minos="$(awk '$1 == "minos" { print $2 }' <<< "$build")"
  sdk="$(awk '$1 == "sdk" { print $2 }' <<< "$build")"
  echo "$arch: minimum macOS $minos, SDK $sdk"
  [ "$minos" = 13.0 ] || fail "$arch needs macOS $minos"
  # macOS gives an app the Liquid Glass look only when it was linked with this SDK or a newer one.
  [ "${sdk%%.*}" -ge 26 ] || fail "$arch was linked with SDK $sdk"
done
size="$(stat -f %z "$exe")"
echo "executable: $size bytes (budget $budget)"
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
