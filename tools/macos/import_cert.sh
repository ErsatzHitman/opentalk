#!/bin/bash
# CI: puts the signing certificate from the repository secrets into a temporary keychain and tells
# tools/macos/bundle.sh to use it (OPENTALK_SIGN_IDENTITY, through $GITHUB_ENV). The first set wins:
#
#   MACOS_DEVELOPER_ID_P12 + MACOS_DEVELOPER_ID_PASSWORD   an Apple "Developer ID Application" certificate
#   MACOS_SELF_SIGNED_P12 + MACOS_SELF_SIGNED_PASSWORD     from tools/macos/make_self_signed.sh
#
# The .p12 files are base64. With neither set it does nothing, and the bundle is signed ad hoc.
set -euo pipefail
if [ -n "${MACOS_DEVELOPER_ID_P12:-}" ]; then
  p12="$MACOS_DEVELOPER_ID_P12" password="${MACOS_DEVELOPER_ID_PASSWORD:-}" name="Developer ID Application"
elif [ -n "${MACOS_SELF_SIGNED_P12:-}" ]; then
  p12="$MACOS_SELF_SIGNED_P12" password="${MACOS_SELF_SIGNED_PASSWORD:-}" name=""
else
  echo "no signing certificate in the secrets: the bundle will be signed ad hoc"
  exit 0
fi

dir="${RUNNER_TEMP:?this script is for CI}"
keychain="$dir/opentalk-signing.keychain-db"
keychain_password="$(uuidgen)"
security create-keychain -p "$keychain_password" "$keychain"
security set-keychain-settings -lut 7200 "$keychain"
security unlock-keychain -p "$keychain_password" "$keychain"
(umask 077 && printf %s "$p12" | base64 -D > "$dir/opentalk.p12")
trap 'rm -f "$dir/opentalk.p12"' EXIT
security import "$dir/opentalk.p12" -k "$keychain" -P "$password" -T /usr/bin/codesign
# Lets codesign use the key without a dialog.
security set-key-partition-list -S apple-tool:,apple: -s -k "$keychain_password" "$keychain" >/dev/null
security list-keychains -d user -s "$keychain" login.keychain-db

# Without -v: a self-signed certificate is not trusted, so it is not listed as valid; codesign takes it all the same.
identity="$(security find-identity -p codesigning "$keychain" | awk -v name="$name" '(name == "" || index($0, name)) && $2 ~ /^[0-9A-F]{40}$/ { print $2; exit }')"
[ -n "$identity" ] || { echo "the .p12 holds no ${name:-code-signing} identity" >&2; exit 1; }
echo "signing identity: $identity"
echo "OPENTALK_SIGN_IDENTITY=$identity" >> "${GITHUB_ENV:-/dev/null}"
