#!/bin/bash
# Builds OpenTalk.app (universal: Apple silicon + Intel) and OpenTalk.dmg.
#
#   tools/macos/bundle.sh [--host-only] [--no-dmg]
#
#   --host-only   build this Mac's architecture only (faster, for local testing)
#   --no-dmg      stop after the signed app
#
# Output: <target dir>/macos/OpenTalk.app, OpenTalk.dmg and OpenTalk.dmg.sha256.
#
# Signing (hardened runtime, microphone entitlement):
#   OPENTALK_SIGN_IDENTITY   hash or name of a code-signing identity in a keychain; tools/macos/import_cert.sh
#                            sets it from the CI secrets. Unset: ad hoc, which needs no certificate but makes
#                            macOS forget the app's permissions at every update (docs/DEVELOPMENT.md, "Signing").
#   NOTARY_KEY_P8, NOTARY_KEY_ID, NOTARY_ISSUER_ID
#                            App Store Connect API key: with a Developer ID identity, also notarizes and staples.
set -euo pipefail
cd "$(dirname "$0")/../.."

host_only=0 dmg=1
for arg in "$@"; do
  case "$arg" in
    --host-only) host_only=1 ;;
    --no-dmg) dmg=0 ;;
    *) echo "usage: $0 [--host-only] [--no-dmg]" >&2; exit 2 ;;
  esac
done

export MACOSX_DEPLOYMENT_TARGET=13.0
bundle_id=com.opentalk.OpenTalk
target_dir="${CARGO_TARGET_DIR:-target}"
out="$target_dir/macos"
app="$out/OpenTalk.app"
version="$(sed -n 's/^version = "\(.*\)"/\1/p' Cargo.toml | head -n 1)"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

# --- executable ---
triples=(aarch64-apple-darwin x86_64-apple-darwin)
[ "$host_only" = 0 ] || triples=("$(rustc -vV | sed -n 's/^host: //p')")
slices=()
for t in "${triples[@]}"; do
  if command -v rustup >/dev/null; then rustup target add "$t"; fi
  cargo build --release --locked --target "$t"
  slices+=("$target_dir/$t/release/opentalk")
done

rm -rf "$app" "$out/OpenTalk.dmg" "$out/OpenTalk.dmg.sha256"
mkdir -p "$app/Contents/MacOS" "$app/Contents/Resources"
lipo -create -output "$app/Contents/MacOS/OpenTalk" "${slices[@]}"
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
identity="${OPENTALK_SIGN_IDENTITY:-}"
developer_id=0
sign=(codesign --force --identifier "$bundle_id" --options runtime --entitlements assets/macos/OpenTalk.entitlements)
if [ -z "$identity" ]; then
  echo "signing ad hoc"
  sign+=(--sign -)
elif security find-identity -v -p codesigning | grep -F -- "$identity" | grep "Developer ID Application" >/dev/null; then
  echo "signing with Developer ID"
  developer_id=1
  sign+=(--timestamp --sign "$identity")
else
  echo "signing with identity $identity"
  sign+=(--timestamp=none --sign "$identity")
fi
"${sign[@]}" "$app"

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
