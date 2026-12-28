#!/bin/bash
# Builds OpenTalk.app (universal: Apple silicon + Intel) and OpenTalk.dmg.
#
#   tools/macos/bundle.sh [--host-only] [--no-dmg]
#
#   --host-only   build for Apple silicon only (faster, for local testing)
#   --no-dmg      stop after the signed app
#
# Needs tools/native/build.sh to have run. Runs on Apple silicon only: Blood has no toolchain for Intel Macs,
# but it builds for them.
#
# Output: build/macos/OpenTalk.app, OpenTalk.dmg and OpenTalk.dmg.sha256.
#
# Signing (tools/macos/sign.sh):
#   OPENTALK_SIGN_IDENTITY   hash or name of a code-signing identity in a keychain; tools/macos/import_cert.sh
#                            sets it from the CI secrets. Unset: ad hoc, which needs no certificate but makes
#                            macOS forget the app's permissions at every update (docs/DEVELOPMENT.md, "Signing").
#   NOTARY_KEY_P8, NOTARY_KEY_ID, NOTARY_ISSUER_ID
#                            App Store Connect API key: with a Developer ID identity, also notarizes and staples.
set -euo pipefail
cd "$(dirname "$0")/../.."
. tools/native/config.sh

host_only=0 dmg=1
for arg in "$@"; do
  case "$arg" in
    --host-only) host_only=1 ;;
    --no-dmg) dmg=0 ;;
    *) echo "usage: $0 [--host-only] [--no-dmg]" >&2; exit 2 ;;
  esac
done

out=build/macos
app="$out/OpenTalk.app"
version="$(app_version)"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

# --- executable ---
mkdir -p "$out"
for lib in "$BRIDGE_VENDOR/mac/librunebridge.dylib" "$LOOPBACK_DIR/ot-net.dylib"; do
  [ -f "$lib" ] || { echo "$lib is missing: run tools/native/build.sh" >&2; exit 1; }
done
build() { (cd "$APP_DIR" && BLOOD_CC="$OLDPWD/tools/macos/cc/clang" blood build "$APP_ENTRY" --target "$1" -o "$2"); }
build macos-arm64 "$tmp/opentalk-arm64"
slices=("$tmp/opentalk-arm64")
if [ "$host_only" = 0 ]; then
  # "generic": the CPU of this Mac says nothing about an Intel one
  BLOOD_CPU=generic build macos-x64 "$tmp/opentalk-x64"
  slices+=("$tmp/opentalk-x64")
fi

rm -rf "$app" "$out/OpenTalk.dmg" "$out/OpenTalk.dmg.sha256"
mkdir -p "$app/Contents/MacOS" "$app/Contents/Resources" "$app/Contents/Frameworks"
lipo -create -output "$app/Contents/MacOS/OpenTalk" "${slices[@]}"
cp "$BRIDGE_VENDOR/mac/librunebridge.dylib" "$app/Contents/Frameworks/"
cp "$LOOPBACK_DIR/ot-net.dylib" "$app/Contents/MacOS/" # not loaded by the app but into the local speech server
sed "s/@VERSION@/$version/g" assets/macos/Info.plist > "$app/Contents/Info.plist"
cp LICENSE THIRD_PARTY_NOTICES.md "$app/Contents/Resources/"

# --- icon ---
iconutil -c icns -o "$app/Contents/Resources/OpenTalk.icns" assets/macos/OpenTalk.iconset
# macOS 26 and later draw the layered Liquid Glass icon from Assets.car. Only actool of Xcode 26 or
# newer can compile it, and it crashes on macOS 15.
xcode="$(xcodebuild -version 2>/dev/null | awk '/^Xcode/ { print int($2) }' || true)"
if [ "${xcode:-0}" -ge 26 ] && [ "$(sw_vers -productVersion | cut -d. -f1)" -ge 26 ]; then
  mkdir "$tmp/icon"
  if ! xcrun actool assets/macos/OpenTalk.icon --compile "$tmp/icon" --app-icon OpenTalk \
      --platform macosx --minimum-deployment-target "$MACOSX_DEPLOYMENT_TARGET" \
      --output-partial-info-plist "$tmp/icon.plist" --output-format human-readable-text --errors --warnings \
      || [ ! -s "$tmp/icon/Assets.car" ]; then
    echo "actool could not compile assets/macos/OpenTalk.icon" >&2
    exit 1
  fi
  cp "$tmp/icon/Assets.car" "$app/Contents/Resources/"
  plutil -insert CFBundleIconName -string OpenTalk "$app/Contents/Info.plist"
else
  echo "note: no Xcode 26 on macOS 26 or later here; the app gets the plain icon only"
fi

# --- signature ---
tools/macos/sign.sh "$app"
developer_id=0 identity="${OPENTALK_SIGN_IDENTITY:-}"
if codesign -d --verbose=2 "$app" 2>&1 | grep "^Authority=Developer ID Application" >/dev/null; then developer_id=1; fi

# $1: the file to submit.
notarize() {
  xcrun notarytool submit "$1" --key "$tmp/notary.p8" --key-id "$NOTARY_KEY_ID" --issuer "$NOTARY_ISSUER_ID" --wait --timeout 30m
}
notary=0
if [ "$developer_id" = 1 ] && [ -n "${NOTARY_KEY_P8:-}" ]; then
  notary=1
  (umask 077 && printf '%s\n' "$NOTARY_KEY_P8" > "$tmp/notary.p8")
  # The app is notarized before it goes into the image, so that its copy in Applications carries the ticket.
  ditto -c -k --keepParent "$app" "$tmp/app.zip"
  notarize "$tmp/app.zip"
  xcrun stapler staple "$app"
fi

# --- disk image ---
if [ "$dmg" = 1 ]; then
  image="$out/OpenTalk.dmg"
  mkdir "$tmp/dmg"
  ditto "$app" "$tmp/dmg/OpenTalk.app"
  ln -s /Applications "$tmp/dmg/Applications"
  for try in 1 2 3 4 5; do # hdiutil fails now and then with "Resource busy"
    hdiutil create -volname OpenTalk -srcfolder "$tmp/dmg" -fs HFS+ -format UDZO -ov "$image" && break
    [ "$try" -lt 5 ] || exit 1
    sleep $((try * 5))
  done
  if [ "$developer_id" = 1 ]; then codesign --timestamp --sign "$identity" "$image"; fi
  if [ "$notary" = 1 ]; then
    notarize "$image"
    xcrun stapler staple "$image"
  fi
  (cd "$out" && shasum -a 256 OpenTalk.dmg > OpenTalk.dmg.sha256)
fi
echo "done: $out"
