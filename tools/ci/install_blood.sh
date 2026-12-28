#!/bin/bash
# Installs the Blood toolchain on Linux and macOS, checked against the hashes below.
#
#   tools/ci/install_blood.sh [ROOT]     ROOT defaults to ~/.blood
#
# Blood's own installer compares the archive with a list from the same release, which would accept a release
# that was changed later. This gives it our list. Adds `blood` to PATH for the next steps of a GitHub job.
set -euo pipefail
cd "$(dirname "$0")/../.."
. tools/native/config.sh
root="${1:-$HOME/.blood}"

case "$(uname -s) $(uname -m)" in
  "Linux x86_64")               name=linux-x86_64 sum=0c5e90877eda2a174500dbe02f37b35b0c5e771a7e60919b3eb42cb517fd7e84 ;;
  "Linux aarch64")              name=linux-arm64  sum=68a0dd09f4386ee8a39c4120857e015fc94afa1830ca98341bb7a0fb294b2249 ;;
  "Darwin arm64")               name=macos-arm64  sum=d480f13c805a11a829297fd5dcc9cb0cef71fbcbbacae87725dd3edaabdbe566 ;;
  *) echo "Blood has no toolchain for $(uname -s) $(uname -m)" >&2; exit 1 ;;
esac
file="blood-$BLOOD_VERSION-$name.tar.gz"
installer=274a4dcb8b763c0f565110f77aa764f26b1d46dd071cbed569ecf195ede8adb3

if ! "$root/bin/blood" --version 2>/dev/null | grep -qF "$BLOOD_VERSION"; then
  tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
  fetch "https://github.com/anomalyco/blood/releases/download/v$BLOOD_VERSION/$file" "$sum" "$tmp/$file"
  fetch "https://raw.githubusercontent.com/anomalyco/blood/v$BLOOD_VERSION/tools/install/install.sh" "$installer" "$tmp/install.sh"
  echo "$sum  $file" > "$tmp/SHA256SUMS.txt"
  sh "$tmp/install.sh" --version "$BLOOD_VERSION" --archive "$tmp/$file" --checksums "$tmp/SHA256SUMS.txt" --root "$root"
fi
[ -z "${GITHUB_PATH:-}" ] || echo "$root/bin" >> "$GITHUB_PATH"
"$root/bin/blood" --version
