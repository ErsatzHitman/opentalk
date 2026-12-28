#!/bin/bash
# Signs OpenTalk.app and the two libraries in it: hardened runtime, microphone entitlement.
#
#   tools/macos/sign.sh OpenTalk.app
#
# OPENTALK_SIGN_IDENTITY is the hash or name of a code-signing identity in a keychain. Unset: ad hoc.
set -euo pipefail
app=$(cd "$1" && pwd)
cd "$(dirname "$0")/../.."
id=com.opentalk.OpenTalk # must never change: permissions and the keychain item belong to it
tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT

identity="${OPENTALK_SIGN_IDENTITY:-}"
developer_id=0
entitlements=assets/macos/OpenTalk.entitlements
sign=(codesign --force --options runtime)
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
# The hardened runtime loads only libraries with the same Team ID. Ad hoc and self-signed signatures have none, so
# without this entitlement the app would die at the start with "Library not loaded: @rpath/librunebridge.dylib ...
# mapping process and mapped file (non-platform) have different Team IDs". A Developer ID build does not get it.
if [ "$developer_id" = 0 ]; then
  cp "$entitlements" "$tmp/app.entitlements"
  /usr/libexec/PlistBuddy -c "Add :com.apple.security.cs.disable-library-validation bool true" "$tmp/app.entitlements"
  entitlements="$tmp/app.entitlements"
fi
# From the inside out: signing the app seals the libraries' signatures
"${sign[@]}" --identifier "$id.runebridge" "$app/Contents/Frameworks/librunebridge.dylib"
"${sign[@]}" --identifier "$id.ot-net" "$app/Contents/MacOS/ot-net.dylib"
"${sign[@]}" --identifier "$id" --entitlements "$entitlements" "$app"
