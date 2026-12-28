# shellcheck shell=bash disable=SC2034
# Versions, hashes and places shared by the build scripts. Sourced by bash; run from the repository root.
export BLOOD_VERSION=0.0.25          # also in app/workspace.blood; install_blood.sh and install_blood.ps1 hold the hashes
export RUST_VERSION=1.99.1           # the toolchain Rune is built with (also in bridge/rust-toolchain.toml)

APP_DIR=app                          # the Blood workspace: every `blood` command runs in it
APP_ENTRY=opentalk.main              # what `blood build` gets
APP_MANIFEST=app/opentalk/package.blood  # its `version:` is the app's version
BRIDGE_CRATE=bridge                  # the Rust crate around Rune; Cargo.lock pins Rune's commit

# Where the packages' `Link { lib_dirs }` point. Created by tools/native/build.sh, not in git.
BRIDGE_VENDOR=app/ui/vendor
CURL_VENDOR=app/net/vendor/win-x64
SODIUM_VENDOR=app/seal/native
TEAR_VENDOR=app/tearkit/vendor/lib   # only tests link it
# ot-net.so, .dylib or .dll: goes beside the program, which loads it into the local speech server
LOOPBACK_DIR=build/native/loopback

CURL_VERSION=8.24.0
CURL_SHA256=879678355aba249bff88332d297dae28c606dbd435720faa52d166c2abf15ef4   # .tar.gz; the PGP signature was checked by hand
SODIUM_VERSION=1.0.22
SODIUM_SHA256=adbdd8f16149e81ac6078a03aca6fc03b592b89ef7b5ed83841c086191be3349   # signature checked by hand

TEAR_REV=1e5ab1d4652a0a401b8fd033f3398ed2b4750b11 # its property tests come as source only

export MACOSX_DEPLOYMENT_TARGET=15.0 # also in assets/macos/Info.plist and tools/macos/check.sh

app_version() { sed -n 's/^ *version: *"\([^"]*\)".*/\1/p' "$APP_MANIFEST" | head -n 1; }

sha256() { if command -v sha256sum >/dev/null; then sha256sum "$@"; else shasum -a 256 "$@"; fi; }

# $1: folder. Writes <file>.sha256 next to every other argument in that folder.
write_sums() { local d=$1 f; shift; for f in "$@"; do (cd "$d" && sha256 "$f" | tr -d '*' > "$f.sha256"); done; }

# $1 url, $2 sha256, $3 file. A wrong hash removes the file and stops the build.
fetch() {
  curl --fail --silent --show-error --location --proto '=https' --retry 4 --retry-all-errors -o "$3" "$1"
  local got; got=$(sha256 "$3" | cut -d' ' -f1 | tr -d '\\')
  if [ "$got" != "$2" ]; then rm -f "$3"; echo "wrong SHA-256 for $1: $got, expected $2" >&2; return 1; fi
}
