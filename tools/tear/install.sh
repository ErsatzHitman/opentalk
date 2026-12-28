#!/bin/bash
# Fetches what our Tear tests need and git does not hold, and prints where the program is:
#   build/tear/<version>/tear    the program that plays the models, from npm, checked against the hashes below
#   app/tearkit/vendor/lib/...   the library for the properties, which npm does not have: tools/native/build.sh builds
#                                it from the commit in tools/native/config.sh
# The two belong together: 0.4.0 was made from that commit.
#
#   tools/tear/install.sh
#
# The hashes are of the archives whose SHA-512 is the one npm's lock file has.
set -euo pipefail
cd "$(dirname "$0")/../.."
. tools/native/config.sh
version=0.4.0

exe=tear
case "$(uname -s) $(uname -m)" in
  "Linux x86_64")  name=linux-x64    lib=linux/libtear_pbt_ffi.a sum=708485c9c92655f7056d74cbaf75da3beca431db2484850cc3c3df320e5307e5 ;;
  "Linux aarch64") name=linux-arm64  lib=linux/libtear_pbt_ffi.a sum=a21c95e7aa70664380b17f114392e320a82af5ba16310af7bb2b2b94ce91d7b1 ;;
  "Darwin arm64")  name=darwin-arm64 lib=macos/libtear_pbt_ffi.a sum=3b427af2e0ea9405011fc3b56e0d6740f8506778fb2b06492a295e9e02b9747a ;;
  "Darwin x86_64") name=darwin-x64   lib=macos/libtear_pbt_ffi.a sum=d32171b892a2d286ef2fc0aa68fe9b21803dd94777579545f0ccaa0646d7602f ;;
  MINGW*|MSYS*)    name=win32-x64    lib=windows/tear_pbt_ffi.lib exe=tear.exe sum=807239450fa3ceb35c7059560d918cc01aea9970093faf5d3f999230f00392f6 ;;
  *) echo "Tear has no program for $(uname -s) $(uname -m)" >&2; exit 1 ;;
esac

place="$PWD/build/tear/$version"
if [ ! -x "$place/$exe" ]; then
  tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
  fetch "https://registry.npmjs.org/@anomaly/tear-cli-$name/-/tear-cli-$name-$version.tgz" "$sum" "$tmp/tear.tgz"
  mkdir "$tmp/out"
  tar -xzf "$tmp/tear.tgz" -C "$tmp/out" "package/bin/$exe"
  mkdir -p "$place"
  install -m 755 "$tmp/out/package/bin/$exe" "$place/$exe"
fi
if [ ! -f "$TEAR_VENDOR/$lib" ]; then tools/native/build.sh tear >&2; fi
echo "$place/$exe"
