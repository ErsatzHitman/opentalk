#!/usr/bin/env bash
# Developer convenience only: Gradle does NOT call this script (from PowerShell or an IDE `bash` can
# resolve to the WSL launcher); the BuildRustJni task runs `cargo ndk` directly.
# Usage: scripts/build-rust.sh [outDir] [abi ...]   (defaults: ../rust/jniLibs, arm64-v8a x86_64)
set -euo pipefail
# Extra PATH entries (e.g. a mingw-w64 bin dir providing dlltool on a windows-gnu host) via OPENTALK_RUST_EXTRA_PATH.
export PATH="$HOME/.cargo/bin:${OPENTALK_RUST_EXTRA_PATH:+$OPENTALK_RUST_EXTRA_PATH:}$PATH"
: "${ANDROID_HOME:?Set ANDROID_HOME to your Android SDK directory}"
export ANDROID_HOME
if [ -z "${ANDROID_NDK_HOME:-}" ]; then
  ANDROID_NDK_HOME="$(ls -d "$ANDROID_HOME"/ndk/28.2.13676358 2>/dev/null | head -n1)"
  export ANDROID_NDK_HOME
fi
here="$(cd "$(dirname "$0")" && pwd)"
out="${1:-$here/../rust/jniLibs}"
shift || true
abis=("${@:-arm64-v8a x86_64}")
targets=()
for a in ${abis[@]}; do targets+=(-t "$a"); done
cd "$here/../rust"
cargo ndk "${targets[@]}" -o "$out" build --release
