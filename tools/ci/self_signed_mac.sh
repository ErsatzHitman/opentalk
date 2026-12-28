#!/bin/bash
# Tests on a Mac that permissions survive an update when both versions are signed with the same self-signed
# certificate, and that an app signed that way still loads its library. Makes a throwaway certificate: no secret is
# needed. For CI, because import_cert.sh changes the keychains of the user it runs as.
#
#   tools/ci/self_signed_mac.sh OpenTalk.app
#
# OPENSSL names another openssl than Apple's; once with OpenSSL 3, which is what make_self_signed.sh meets on Linux.
set -euo pipefail
app=$(cd "$1" && pwd)
cd "$(dirname "$0")/../.."
tmp=$(mktemp -d "${RUNNER_TEMP:?this script is for CI}/self-signed.XXXXXX")
"${OPENSSL:-/usr/bin/openssl}" version
tools/macos/make_self_signed.sh "$tmp/id.p12" throwaway
MACOS_DEVELOPER_ID_P12='' MACOS_SELF_SIGNED_P12="$(base64 -i "$tmp/id.p12")" MACOS_SELF_SIGNED_PASSWORD=throwaway \
  GITHUB_ENV="$tmp/identity" tools/macos/import_cert.sh
# shellcheck source=/dev/null
. "$tmp/identity"; export OPENTALK_SIGN_IDENTITY
for v in 1 2; do
  ditto "$app" "$tmp/build$v/OpenTalk.app"
  plutil -replace CFBundleVersion -string "$v" "$tmp/build$v/OpenTalk.app/Contents/Info.plist"
  tools/macos/sign.sh "$tmp/build$v/OpenTalk.app"
done
# What macOS stores with a permission is build 1's requirement; build 2 has to meet it.
requirement="$(codesign -d -r- "$tmp/build1/OpenTalk.app" 2>/dev/null | sed -n 's/^.*designated => //p')"
echo "$requirement"
[[ "$requirement" == *certificate* ]]
codesign --verify --strict -R="$requirement" "$tmp/build2/OpenTalk.app"
tools/ci/selftest.sh "$tmp/build2/OpenTalk.app/Contents/MacOS/OpenTalk"
echo "the update keeps the permissions"
